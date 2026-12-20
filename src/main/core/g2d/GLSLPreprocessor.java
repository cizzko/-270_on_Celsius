package core.g2d;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import it.unimi.dsi.fastutil.objects.ObjectLists;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class GLSLPreprocessor {
    private static final char LINE_SEPARATOR = '\n';

    // ВНИМАНИЕ: таблица фиксированных uniform ID должна совпадать с
    // UniformCollector.FIXED_LOCATIONS в buildSrc (GLSLPreprocessorTask генерирует
    // из неё core.gen.Uniforms). Иначе runtime-локации разойдутся с константами.
    private static final Object2IntLinkedOpenHashMap<String> FIXED_LOCATIONS = new Object2IntLinkedOpenHashMap<>();

    static {
        FIXED_LOCATIONS.put("u_texture", 0);
        FIXED_LOCATIONS.put("u_logical_ratio", 1);
        FIXED_LOCATIONS.put("u_camera_pos", 2);
    }

    static class VariableInfo {
        String name;
        int location;
        String type;
        boolean hasLayout;
        String keyword;
        int size = 1;
        String arrayShape = "";

        VariableInfo(String name, int location, String type, boolean hasLayout, String keyword) {
            this.name = name;
            this.location = location;
            this.type = type;
            this.hasLayout = hasLayout;
            this.keyword = keyword;
        }
    }

    private static final Pattern GLSL_PATTERN = Pattern.compile(
            "(?:layout\\s*\\(([^)]*)\\)\\s*)?(?:\\b(flat|smooth|noperspective|centroid|sample)\\s+)?\\b(uniform|in|out)\\s+((?:(?:highp|mediump|lowp)\\s+)?\\w+)\\s+([^;{}]+);",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern COMMENT_PATTERN = Pattern.compile(
            "/\\*.*?\\*/|//[^\\n]*",
            Pattern.DOTALL
    );
    private static final Pattern LOCATION_PATTERN = Pattern.compile(
            "\\blocation\\s*=\\s*(\\d+)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern LOCATION_PART_PATTERN = Pattern.compile(
            "^location\\s*=\\s*\\d+$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern DECLARATOR_NAME_PATTERN = Pattern.compile(
            "^\\s*(\\w+)"
    );
    private static final Pattern ARRAY_SIZE_PATTERN = Pattern.compile(
            "\\[\\s*(\\d+)\\s*\\]"
    );
    private static final Pattern PRECISION_PATTERN = Pattern.compile(
            "^(?:highp|mediump|lowp)\\s+",
            Pattern.CASE_INSENSITIVE
    );


    public record PipelineResult(
            String shaderName,
            String modifiedVertexSource,
            String modifiedFragmentSource
    ) {
    }

    public static PipelineResult processPipeline(String shaderName, String vertSource, String fragSource,
                                                 List<String> injectedText,
                                                 boolean explicitUniformLocations,
                                                 boolean explicitOutLocations,
                                                 boolean bindlessSamplers) {
        String modifiedVert;
        String modifiedFrag;

        var errors = new ObjectArrayList<String>();
        if (explicitUniformLocations || explicitOutLocations) {
            var vertVariables = parseVariables(vertSource);
            var fragVariables = parseVariables(fragSource);

            var vertIns = filterByKeyword(vertVariables, "in");
            assignPoolLocations(vertIns, errors, "in (vertex)");

            var vertOuts = filterByKeyword(vertVariables, "out");
            var fragIns = filterByKeyword(fragVariables, "in");

            var interstageVariables = new LinkedHashMap<String, VariableInfo>();
            mergeInterstage(interstageVariables, vertOuts, errors, shaderName + " (vert out)");
            mergeInterstage(interstageVariables, fragIns, errors, shaderName + " (frag in)");

            assignPoolLocations(interstageVariables.values(), errors, "interstage io");

            var unifiedUniforms = new LinkedHashMap<String, VariableInfo>();
            mergeUniforms(unifiedUniforms, vertVariables, errors, shaderName);
            mergeUniforms(unifiedUniforms, fragVariables, errors, shaderName);

            assignPoolLocations(unifiedUniforms.values(), errors, "uniform");

            if (!errors.isEmpty()) {
                throw new IllegalArgumentException("Ошибки при валидации GLSL:\n" + String.join("\n", errors));
            }

            modifiedVert = rebuildShaderText(vertSource, unifiedUniforms, interstageVariables, vertIns,
                    explicitUniformLocations, explicitOutLocations, bindlessSamplers);
            modifiedFrag = rebuildShaderText(fragSource, unifiedUniforms, interstageVariables, ObjectLists.emptyList(),
                    explicitUniformLocations, explicitOutLocations, bindlessSamplers);
        } else {
            modifiedVert = vertSource;
            modifiedFrag = fragSource;
        }

        modifiedVert = injectHeaderText(modifiedVert, injectedText);
        modifiedFrag = injectHeaderText(modifiedFrag, injectedText);

        return new PipelineResult(shaderName, modifiedVert, modifiedFrag);
    }

    /**
     * Проставляет monotonic uniform locations для compute-шейдера так же, как их нумерует
     * UniformCollector для сгенерированного core.gen.Uniforms. Остальной текст шейдера
     * (включая #version и layout у SSBO) не изменяется: препроцессинг нужен только для
     * явных uniform locations, чтобы константы Uniforms.* совпадали с реальными локациями GL.
     */
    public static String processComputeUniformLocations(String shaderName, String source) {
        var errors = new ObjectArrayList<String>();
        var variables = parseVariables(source);
        var unifiedUniforms = new LinkedHashMap<String, VariableInfo>();
        mergeUniforms(unifiedUniforms, variables, errors, shaderName);
        assignPoolLocations(unifiedUniforms.values(), errors, "uniform");
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("Ошибки при валидации GLSL:\n" + String.join("\n", errors));
        }
        return rebuildShaderText(source, unifiedUniforms, new LinkedHashMap<>(), ObjectLists.emptyList(),
                true, false, false);
    }

    private static String stripComments(String source) {
        Matcher matcher = COMMENT_PATTERN.matcher(source);
        var sb = new StringBuilder(source.length());
        while (matcher.find()) {
            String comment = matcher.group();
            var replacement = new StringBuilder(comment.length());
            for (int i = 0; i < comment.length(); i++) {
                replacement.append(comment.charAt(i) == LINE_SEPARATOR ? LINE_SEPARATOR : ' ');
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement.toString()));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static int advanceParenDepth(String source, int from, int to, int depth) {
        for (int i = from; i < to; i++) {
            char c = source.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')' && depth > 0) {
                depth--;
            }
        }
        return depth;
    }

    private static ObjectArrayList<VariableInfo> parseVariables(String source) {
        var list = new ObjectArrayList<VariableInfo>();
        String withoutComments = stripComments(source);
        Matcher matcher = GLSL_PATTERN.matcher(withoutComments);
        int parenDepth = 0;
        int scanPos = 0;
        while (matcher.find()) {
            parenDepth = advanceParenDepth(withoutComments, scanPos, matcher.start(), parenDepth);
            scanPos = matcher.start();
            if (parenDepth > 0) {
                continue;
            }

            String layoutBody = matcher.group(1);
            String keyword = matcher.group(3).toLowerCase(Locale.ROOT);
            String type = PRECISION_PATTERN.matcher(matcher.group(4).trim()).replaceFirst("");
            String declarators = matcher.group(5);

            int baseLocation = -1;
            boolean hasLayout = false;
            if (layoutBody != null) {
                Matcher locationMatcher = LOCATION_PATTERN.matcher(layoutBody);
                if (locationMatcher.find()) {
                    baseLocation = Integer.parseInt(locationMatcher.group(1));
                    hasLayout = true;
                }
            }

            int declaratorOffset = 0;
            // Размер, занимаемый переменной в пуле локаций (матрицы и массивы),
            // должен совпадать с UniformCollector.parseVariables — от него зависит
            // порядок нумерации в core.gen.Uniforms.
            int baseSpan = baseTypeLocationSpan(type);
            for (String rawDeclarator : declarators.split(",")) {
                Matcher nameMatcher = DECLARATOR_NAME_PATTERN.matcher(rawDeclarator);
                if (!nameMatcher.find()) {
                    continue;
                }
                String name = nameMatcher.group(1);
                int span = baseSpan * arrayDimensionProduct(rawDeclarator);
                int location = hasLayout ? baseLocation + declaratorOffset : -1;
                var info = new VariableInfo(name, location, type, hasLayout, keyword);
                info.size = span;
                info.arrayShape = arrayShape(rawDeclarator);
                list.add(info);
                declaratorOffset += span;
            }
        }
        return list;
    }

    // ВНИМАНИЕ: вместе с UniformCollector.baseTypeLocationSpan /
    // arrayDimensionProduct определяет число локаций для матриц и массивов.
    // Синхронизировать с buildSrc при изменении логики нумерации.
    private static int baseTypeLocationSpan(String type) {
        var normalized = type.toLowerCase(Locale.ROOT);
        int matIndex = normalized.startsWith("dmat") ? 1 : 0;
        if (matIndex > normalized.length() - 3
                || !normalized.startsWith("mat", matIndex)) {
            return 1;
        }
        int digitIndex = matIndex + 3;
        if (digitIndex >= normalized.length()) {
            return 1;
        }
        char digit = normalized.charAt(digitIndex);
        if (digit < '0' || digit > '9') {
            return 1;
        }
        return Math.max(1, digit - '0');
    }

    private static int arrayDimensionProduct(String declarator) {
        int product = 1;
        Matcher matcher = ARRAY_SIZE_PATTERN.matcher(declarator);
        while (matcher.find()) {
            try {
                product *= Math.max(1, Integer.parseInt(matcher.group(1)));
            } catch (NumberFormatException ignored) {
            }
        }
        return product;
    }

    // ВНИМАНИЕ: форма массива (например "2x2") и её описание должны вычисляться
    // так же, как в UniformCollector.arrayShape/describeArrayShape: используются
    // при проверке конфликтов объявлений между стадиями/файлами.
    private static String arrayShape(String declarator) {
        var shape = new StringBuilder();
        Matcher matcher = ARRAY_SIZE_PATTERN.matcher(declarator);
        while (matcher.find()) {
            if (shape.length() > 0) {
                shape.append('x');
            }
            try {
                shape.append(Math.max(1, Integer.parseInt(matcher.group(1))));
            } catch (NumberFormatException ignored) {
                shape.append(1);
            }
        }
        return shape.toString();
    }

    private static String describeArrayShape(String shape) {
        return shape.isEmpty() ? "scalar" : "[" + shape.replace("x", "][") + "]";
    }

    private static ObjectArrayList<VariableInfo> filterByKeyword(ObjectArrayList<VariableInfo> src, String keyword) {
        var filtered = new ObjectArrayList<VariableInfo>();
        for (var var : src) {
            if (keyword.equals(var.keyword)) filtered.add(var);
        }
        return filtered;
    }

    // ВНИМАНИЕ: проверки конфликтов (тип/размер/форма массива/локация) должны
    // совпадать с UniformCollector.mergeInterstage в buildSrc.
    private static void mergeInterstage(Map<String, VariableInfo> unified,
                                        ObjectArrayList<VariableInfo> vars,
                                        ObjectArrayList<String> errors,
                                        String stageLabel) {
        for (var var : vars) {
            if (unified.containsKey(var.name)) {
                VariableInfo existing = unified.get(var.name);
                if (!existing.type.equals(var.type)) {
                    errors.add(String.format("Конфликт типов для переменной '%s' между стадиями: '%s' и '%s' (%s)",
                            var.name, existing.type, var.type, stageLabel));
                }
                if (existing.size != var.size) {
                    errors.add(String.format("Конфликт размера (числа локаций) для переменной '%s' между стадиями: %d и %d (%s)",
                            var.name, existing.size, var.size, stageLabel));
                }
                if (!existing.arrayShape.equals(var.arrayShape)) {
                    errors.add(String.format("Конфликт формы массива для переменной '%s' между стадиями: %s и %s (%s)",
                            var.name, describeArrayShape(existing.arrayShape), describeArrayShape(var.arrayShape), stageLabel));
                }
                if (var.hasLayout && existing.hasLayout && var.location != existing.location) {
                    errors.add(String.format("Конфликт локаций для переменной '%s': %d и %d (%s)",
                            var.name, existing.location, var.location, stageLabel));
                }
                if (var.hasLayout && !existing.hasLayout) {
                    existing.location = var.location;
                    existing.hasLayout = true;
                }
            } else {
                var info = new VariableInfo(var.name, var.location, var.type, var.hasLayout, var.keyword);
                info.size = var.size;
                info.arrayShape = var.arrayShape;
                unified.put(var.name, info);
            }
        }
    }

    // ВНИМАНИЕ: проверки конфликтов (тип/размер/форма массива/локация) должны
    // совпадать с UniformCollector.mergeUniforms в buildSrc — выполняются перед
    // нумерацией локаций.
    private static void mergeUniforms(Map<String, VariableInfo> unified,
                                      ObjectArrayList<VariableInfo> shaderVars,
                                      ObjectArrayList<String> errors,
                                      String fileName) {
        for (var var : shaderVars) {
            if (!"uniform".equals(var.keyword)) continue;

            if (unified.containsKey(var.name)) {
                VariableInfo existing = unified.get(var.name);
                if (!existing.type.equals(var.type)) {
                    errors.add(String.format("Конфликт типов для uniform '%s': '%s' в одном месте и '%s' в файле %s",
                            var.name, existing.type, var.type, fileName));
                }
                if (existing.size != var.size) {
                    errors.add(String.format("Конфликт размера (числа локаций) для uniform '%s': %d в одном месте и %d в файле %s",
                            var.name, existing.size, var.size, fileName));
                }
                if (!existing.arrayShape.equals(var.arrayShape)) {
                    errors.add(String.format("Конфликт формы массива для uniform '%s': %s в одном месте и %s в файле %s",
                            var.name, describeArrayShape(existing.arrayShape), describeArrayShape(var.arrayShape), fileName));
                }
                if (var.hasLayout && existing.hasLayout && var.location != existing.location) {
                    errors.add(String.format("Конфликт явных локаций для uniform '%s': %d и %d (файл %s)",
                            var.name, existing.location, var.location, fileName));
                }
                if (var.hasLayout && !existing.hasLayout) {
                    existing.location = var.location;
                    existing.hasLayout = true;
                }
            } else {
                var info = new VariableInfo(var.name, var.location, var.type, var.hasLayout, "uniform");
                info.size = var.size;
                info.arrayShape = var.arrayShape;
                unified.put(var.name, info);
            }
        }
    }

    // ВНИМАНИЕ: порядок и правила выдачи ID (фиксированные uniform, явные layout,
    // размеры матриц/массивов, резервирование слотов) должны совпадать с
    // UniformCollector.assignPoolLocations в buildSrc, иначе runtime-локации
    // разойдутся с core.gen.Uniforms из GLSLPreprocessorTask.
    private static void assignPoolLocations(
            Collection<VariableInfo> variables,
            ObjectArrayList<String> errors,
            String poolLabel) {

        var withLocation = new ObjectArrayList<VariableInfo>();
        var withoutLocation = new ObjectArrayList<VariableInfo>();
        var usedLocations = new IntOpenHashSet();
        // Фиксированная локация резервируется только если сам фиксированный uniform
        // объявлен в шейдере. Иначе шейдеры без этих констант (например heatHaze)
        // начинают нумерацию с 3 вместо 0.
        // Синхронизировать с UniformCollector.assignPoolLocations в buildSrc.
        var declaredFixedLocations = new LinkedHashMap<Integer, String>();
        for (VariableInfo var : variables) {
            if ("uniform".equals(var.keyword) && FIXED_LOCATIONS.containsKey(var.name)) {
                declaredFixedLocations.putIfAbsent(FIXED_LOCATIONS.getInt(var.name), var.name);
            }
        }

        for (VariableInfo var : variables) {
            if ("uniform".equals(var.keyword) && FIXED_LOCATIONS.containsKey(var.name)) {
                int fixedLoc = FIXED_LOCATIONS.getInt(var.name);

                if (var.size != 1) {
                    errors.add(String.format(
                            "Конфликт: uniform '%s' с фиксированным глобальным ID %d должен занимать ровно одну локацию (размер %d; массивы и матрицы запрещены)",
                            var.name, fixedLoc, var.size));
                }

                if (var.hasLayout && var.location != fixedLoc) {
                    errors.add(String.format("Конфликт: uniform '%s' имеет глобальный фиксированный ID %d, но в коде задан location = %d",
                            var.name, fixedLoc, var.location));
                }

                var.location = fixedLoc;
                var.hasLayout = true;
                withLocation.add(var);
                for (int offset = 0; offset < var.size; offset++) {
                    usedLocations.add(fixedLoc + offset);
                }
            } else if (var.hasLayout) {
                withLocation.add(var);
                for (int offset = 0; offset < var.size; offset++) {
                    int location = var.location + offset;
                    usedLocations.add(location);
                    if ("uniform".equals(poolLabel)) {
                        String fixedName = declaredFixedLocations.get(location);
                        if (fixedName != null) {
                            errors.add(String.format(
                                    "Конфликт: uniform '%s' с явной локацией %d (размер %d) занимает фиксированную глобальную локацию %d для uniform '%s'",
                                    var.name, var.location, var.size, location, fixedName));
                        }
                    }
                }
            } else {
                withoutLocation.add(var);
            }
        }

        var seenLocations = new IntOpenHashSet();
        for (VariableInfo var : withLocation) {
            for (int offset = 0; offset < var.size; offset++) {
                int location = var.location + offset;
                if (!seenLocations.add(location)) {
                    errors.add(String.format("Дубликат локации %d в пуле %s для переменной '%s'", location, poolLabel, var.name));
                }
            }
        }

        if (!errors.isEmpty()) {
            return;
        }

        int nextLocation = 0;
        for (VariableInfo var : withoutLocation) {
            int candidate = nextLocation;
            search:
            while (true) {
                for (int offset = 0; offset < var.size; offset++) {
                    if (usedLocations.contains(candidate + offset)) {
                        candidate++;
                        continue search;
                    }
                }
                break;
            }
            for (int offset = 0; offset < var.size; offset++) {
                usedLocations.add(candidate + offset);
            }
            var.location = candidate;
            nextLocation = candidate + var.size;
        }
    }

    private static List<String> preservedLayoutParts(String layoutBody) {
        var result = new ArrayList<String>();
        if (layoutBody == null || layoutBody.isBlank()) {
            return result;
        }
        for (String rawPart : layoutBody.split(",")) {
            String part = rawPart.trim();
            if (part.isEmpty() || LOCATION_PART_PATTERN.matcher(part).matches()) {
                continue;
            }
            result.add(part);
        }
        return result;
    }

    private static String rebuildShaderText(
            String source,
            LinkedHashMap<String, VariableInfo> globalUniforms,
            LinkedHashMap<String, VariableInfo> interstageVars,
            ObjectList<VariableInfo> vertInp,
            boolean explicitUniformLocations,
            boolean explicitOutLocations,
            boolean bindlessSamplers)
    {
        String strippedSource = stripComments(source);
        var matcher = GLSL_PATTERN.matcher(strippedSource);
        var out = new StringBuilder(source.length() + 64);
        int lastEnd = 0;
        int parenDepth = 0;
        int scanPos = 0;
        var vertInpMap = new HashMap<String, VariableInfo>();
        for (var var : vertInp) {
            vertInpMap.put(var.name, var);
        }

        while (matcher.find()) {
            parenDepth = advanceParenDepth(strippedSource, scanPos, matcher.start(), parenDepth);
            scanPos = matcher.start();
            if (parenDepth > 0) {
                continue;
            }

            String layoutBody = matcher.group(1);
            String qualifier = matcher.group(2);
            String originalKeyword = matcher.group(3);
            String keyword = originalKeyword.toLowerCase(Locale.ROOT);
            String type = matcher.group(4).trim();
            String declarators = matcher.group(5);
            String[] rawDeclarators = declarators.split(",");

            String lowerType = type.toLowerCase(Locale.ROOT);
            boolean isSampler = "uniform".equals(keyword) && lowerType.contains("sampler");
            boolean isImage = "uniform".equals(keyword) && lowerType.contains("image");
            String bindlessQualifier = null;
            if (bindlessSamplers) {
                if (isSampler) bindlessQualifier = "bindless_sampler";
                else if (isImage) bindlessQualifier = "bindless_image";
            }

            final class Decl {
                String raw;
                int finalLocation = -1;
                boolean needBindless;
            }
            var decls = new ArrayList<Decl>(rawDeclarators.length);
            boolean anyChanged = false;

            for (String rawDeclarator : rawDeclarators) {
                String raw = rawDeclarator.trim();
                Matcher nameMatcher = DECLARATOR_NAME_PATTERN.matcher(raw);
                String name = nameMatcher.find() ? nameMatcher.group(1) : null;

                var decl = new Decl();
                decl.raw = raw;
                decl.needBindless = bindlessQualifier != null;

                if (name != null) {
                    VariableInfo var;
                    switch (keyword) {
                        case "uniform" -> {
                            if ((var = globalUniforms.get(name)) != null) {
                                if (explicitUniformLocations) {
                                    decl.finalLocation = var.location;
                                }
                            }
                        }
                        case "in" -> {
                            var = interstageVars.get(name);
                            if (var != null) {
                                decl.finalLocation = var.location;
                            } else if ((var = vertInpMap.get(name)) != null) {
                                decl.finalLocation = var.location;
                            }
                        }
                        case "out" -> {
                            if (explicitOutLocations && (var = interstageVars.get(name)) != null) {
                                decl.finalLocation = var.location;
                            }
                        }
                    }
                }

                if (decl.finalLocation != -1 || decl.needBindless) {
                    anyChanged = true;
                }
                decls.add(decl);
            }

            if (!anyChanged) {
                continue;
            }

            out.append(source, lastEnd, matcher.start());
            var preservedLayout = preservedLayoutParts(layoutBody);
            String fullKeyword = (qualifier != null) ? qualifier + " " + originalKeyword : originalKeyword;
            for (int i = 0; i < decls.size(); i++) {
                var decl = decls.get(i);
                var layoutParts = new ArrayList<>(preservedLayout);
                if (decl.finalLocation != -1) {
                    layoutParts.add("location = " + decl.finalLocation);
                }
                if (decl.needBindless) {
                    boolean already = false;
                    for (String part : layoutParts) {
                        if (part.equalsIgnoreCase("bindless_sampler") || part.equalsIgnoreCase("bindless_image")) {
                            already = true;
                            break;
                        }
                    }
                    if (!already) {
                        layoutParts.add(bindlessQualifier);
                    }
                }

                if (i > 0) {
                    out.append('\n');
                }
                if (!layoutParts.isEmpty()) {
                    out.append(String.format("layout(%s) %s %s %s;",
                            String.join(", ", layoutParts), fullKeyword, type, decl.raw));
                } else {
                    out.append(String.format("%s %s %s;", fullKeyword, type, decl.raw));
                }
            }
            lastEnd = matcher.end();
        }
        out.append(source, lastEnd, source.length());
        return out.toString();
    }


    private static String injectHeaderText(String content, List<String> injectedText) {
        if (injectedText.isEmpty()) return content;
        var injected = new StringBuilder();
        for (String line : injectedText) {
            injected.append(line).append(LINE_SEPARATOR);
        }
        return injected.append("#line 1").append(LINE_SEPARATOR).append(content).toString();
    }
}
