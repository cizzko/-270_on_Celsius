package core.gen.glsl;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class UniformCollector {
    // ВНИМАНИЕ: таблица фиксированных uniform ID должна совпадать с
    // core.g2d.GLSLPreprocessor.FIXED_LOCATIONS (runtime-препроцессор),
    // иначе сгенерированные core.gen.Uniforms разойдутся с runtime-локациями.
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

    private static final Pattern COMMENT_PATTERN = Pattern.compile(
            "/\\*.*?\\*/|//[^\\n]*",
            Pattern.DOTALL
    );

    // Одна декларация uniform, включая списки через запятую:
    // uniform float u_a, u_b, u_c;
    private static final Pattern UNIFORM_DECLARATION_PATTERN = Pattern.compile(
            "(?:layout\\s*\\(([^)]*)\\)\\s*)?\\buniform\\s+((?:(?:highp|mediump|lowp)\\s+)*)(\\w+)\\s+([^;{}]+);",
            Pattern.CASE_INSENSITIVE | Pattern.MULTILINE
    );
    private static final Pattern LOCATION_PATTERN = Pattern.compile(
            "\\blocation\\s*=\\s*(\\d+)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern DECLARATOR_NAME_PATTERN = Pattern.compile(
            "^\\s*(\\w+)"
    );
    private static final Pattern ARRAY_SIZE_PATTERN = Pattern.compile(
            "\\[\\s*(\\d+)\\s*\\]"
    );

    // Блок хранилища (SSBO) с любыми layout/qualifier-группами перед 'buffer'.
    // Обычные uniform-объявления и uniform interface blocks не матчатся.
    private static final Pattern BUFFER_BLOCK_PATTERN = Pattern.compile(
            "((?:(?:\\blayout\\s*\\([^)]*\\)|\\b(?:coherent|volatile|restrict|readonly|writeonly|flat|smooth|noperspective|centroid|sample|patch|invariant|precise|highp|mediump|lowp|shared|packed)\\b)\\s*)*)\\bbuffer\\s+(\\w+)\\s*\\{",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern LAYOUT_QUALIFIER_PATTERN = Pattern.compile(
            "\\blayout\\s*\\(([^)]*)\\)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern BINDING_PATTERN = Pattern.compile(
            "\\bbinding\\s*=\\s*(\\d+)",
            Pattern.CASE_INSENSITIVE
    );

    private record BufferBlock(String name, Integer binding) {
    }

    public record PipelineResult(
            String shaderName,
            Object2IntOpenHashMap<String> uniformLocations,
            Object2IntOpenHashMap<String> bufferBindings
    ) {
        public PipelineResult(String shaderName, Object2IntOpenHashMap<String> uniformLocations) {
            this(shaderName, uniformLocations, new Object2IntOpenHashMap<>());
        }
    }

    public PipelineResult processPipeline(String shaderName, String... sources) throws IOException {
        var errors = new ObjectArrayList<String>();

        Map<String, VariableInfo> unifiedUniforms = new LinkedHashMap<>();
        Map<String, Integer> unifiedBuffers = new LinkedHashMap<>();
        for (int i = 0; i < sources.length; i++) {
            var variables = parseVariables(sources[i]);
            mergeUniforms(unifiedUniforms, variables, errors, shaderName + "[" + i + "]");
            var bufferBlocks = parseBufferBindings(sources[i]);
            mergeBufferBindings(unifiedBuffers, bufferBlocks, errors, shaderName + "[" + i + "]");
        }

        var uniformList = new ObjectArrayList<>(unifiedUniforms.values());
        var uniformMap = assignPoolLocations(uniformList, errors, "uniform");
        var bufferMap = collectBufferBindings(unifiedBuffers);

        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("Ошибки при валидации GLSL:\n" + String.join("\n", errors));
        }

        return new PipelineResult(shaderName, uniformMap, bufferMap);
    }

    // ВНИМАНИЕ: проверки конфликтов (тип/размер/форма массива/локация) должны
    // совпадать с core.g2d.GLSLPreprocessor.mergeInterstage.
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

    private ObjectArrayList<VariableInfo> parseVariables(String source) {
        var list = new ObjectArrayList<VariableInfo>();
        String withoutComments = stripComments(source);
        Matcher matcher = UNIFORM_DECLARATION_PATTERN.matcher(withoutComments);
        while (matcher.find()) {
            String layoutBody = matcher.group(1);
            String type = matcher.group(3);
            String declarators = matcher.group(4);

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
            // должен совпадать с core.g2d.GLSLPreprocessor.parseVariables — от него
            // зависит порядок нумерации в сгенерированных core.gen.Uniforms.
            int baseSpan = baseTypeLocationSpan(type);
            for (String rawDeclarator : declarators.split(",")) {
                Matcher nameMatcher = DECLARATOR_NAME_PATTERN.matcher(rawDeclarator);
                if (!nameMatcher.find()) {
                    continue;
                }
                String name = nameMatcher.group(1);
                int span = baseSpan * arrayDimensionProduct(rawDeclarator);
                int location = hasLayout ? baseLocation + declaratorOffset : -1;
                var info = new VariableInfo(name, location, type, hasLayout, "uniform");
                info.size = span;
                info.arrayShape = arrayShape(rawDeclarator);
                list.add(info);
                declaratorOffset += span;
            }
        }
        return list;
    }

    // ВНИМАНИЕ: вместе с core.g2d.GLSLPreprocessor.baseTypeLocationSpan /
    // arrayDimensionProduct определяет число локаций для матриц и массивов.
    // Синхронизировать с runtime-препроцессором при изменении нумерации.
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
    // так же, как в core.g2d.GLSLPreprocessor.arrayShape/describeArrayShape:
    // используются при проверке конфликтов объявлений между стадиями/файлами.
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

    private ObjectArrayList<BufferBlock> parseBufferBindings(String source) {
        var list = new ObjectArrayList<BufferBlock>();
        String withoutComments = stripComments(source);
        Matcher matcher = BUFFER_BLOCK_PATTERN.matcher(withoutComments);
        while (matcher.find()) {
            String qualifiers = matcher.group(1);
            String blockName = matcher.group(2);
            Integer binding = findBlockBinding(qualifiers);
            list.add(new BufferBlock(blockName, binding));
        }
        return list;
    }

    private static Integer findBlockBinding(String qualifiers) {
        Matcher layoutMatcher = LAYOUT_QUALIFIER_PATTERN.matcher(qualifiers);
        while (layoutMatcher.find()) {
            Matcher bindingMatcher = BINDING_PATTERN.matcher(layoutMatcher.group(1));
            if (bindingMatcher.find()) {
                return Integer.parseInt(bindingMatcher.group(1));
            }
        }
        return null;
    }

    private void mergeBufferBindings(Map<String, Integer> unified,
                                     ObjectArrayList<BufferBlock> blocks,
                                     ObjectArrayList<String> errors,
                                     String fileName) {
        for (var block : blocks) {
            Integer incoming = block.binding();
            if (unified.containsKey(block.name())) {
                Integer existing = unified.get(block.name());
                if (existing != null && incoming != null && !existing.equals(incoming)) {
                    errors.add(String.format("Конфликт binding для блока '%s': %d и %d (файл %s)",
                            block.name(), existing, incoming, fileName));
                } else if (existing == null && incoming != null) {
                    unified.put(block.name(), incoming);
                }
            } else {
                unified.put(block.name(), incoming);
            }
        }
    }

    private static Object2IntOpenHashMap<String> collectBufferBindings(Map<String, Integer> unified) {
        var map = new Object2IntOpenHashMap<String>();
        for (var entry : unified.entrySet()) {
            if (entry.getValue() != null) {
                map.put(entry.getKey(), entry.getValue().intValue());
            }
        }
        return map;
    }

    private static String stripComments(String source) {
        return COMMENT_PATTERN.matcher(source).replaceAll(" ");
    }

    private ObjectArrayList<VariableInfo> filterByKeyword(ObjectArrayList<VariableInfo> src, String keyword) {
        var filtered = new ObjectArrayList<VariableInfo>();
        for (var var : src) {
            if (keyword.equals(var.keyword)) filtered.add(var);
        }
        return filtered;
    }

    // ВНИМАНИЕ: проверки конфликтов (тип/размер/форма массива/локация) должны
    // совпадать с core.g2d.GLSLPreprocessor.mergeUniforms — выполняются перед
    // нумерацией локаций.
    private void mergeUniforms(Map<String, VariableInfo> unified,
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
    // core.g2d.GLSLPreprocessor.assignPoolLocations, иначе сгенерированные
    // core.gen.Uniforms разойдутся с runtime-локациями.
    private static Object2IntOpenHashMap<String> assignPoolLocations(
            ObjectArrayList<VariableInfo> variables,
            ObjectArrayList<String> errors,
            String poolLabel
    ) {
        var withLocation = new ObjectArrayList<VariableInfo>();
        var withoutLocation = new ObjectArrayList<VariableInfo>();
        var usedLocations = new IntOpenHashSet();
        var locationsMap = new Object2IntOpenHashMap<String>();
        // Фиксированная локация резервируется только если сам фиксированный uniform
        // объявлен в шейдере. Иначе шейдеры без этих констант (например heatHaze)
        // начинают нумерацию с 3 вместо 0.
        // Синхронизировать с core.g2d.GLSLPreprocessor.assignPoolLocations.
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

        if (!errors.isEmpty()) return locationsMap;

        for (VariableInfo var : withLocation) {
            locationsMap.put(var.name, var.location);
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
            locationsMap.put(var.name, candidate);
            var.location = candidate;
            nextLocation = candidate + var.size;
        }

        return locationsMap;
    }
}
