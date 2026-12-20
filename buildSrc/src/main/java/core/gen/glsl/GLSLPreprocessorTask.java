package core.gen.glsl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.gradle.api.DefaultTask;
import org.gradle.api.file.Directory;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.tasks.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

@CacheableTask
public abstract class GLSLPreprocessorTask extends DefaultTask {

    public static final String META_EXT = ".meta.json";
    public static final String JSON_META_EXT = ".json";
    public static final String VERT_EXT = ".vert";
    public static final String FRAG_EXT = ".frag";
    public static final String GLSL_EXT = ".glsl";

    /**
     * Описание поддерживаемого расширения шейдера.
     *
     * @param suffix    расширение файла шейдера
     * @param metaField имя поля в metadata json, которое может явно задать файл шейдера
     *                  (например, "vertex" / "fragment" / "compute")
     */
    public record ShaderExtension(String suffix, String metaField) {
        public ShaderExtension(String suffix) {
            this(suffix, null);
        }
    }

    /**
     * Центральный список поддерживаемых расширений шейдеров.
     * Чтобы добавить новое расширение, достаточно добавить запись сюда — поиск,
     * чтение metadata и генерация будут работать для него автоматически.
     */
    public static final List<ShaderExtension> SHADER_EXTENSIONS = List.of(
            new ShaderExtension(VERT_EXT, "vertex"),
            new ShaderExtension(FRAG_EXT, "fragment"),
            new ShaderExtension(GLSL_EXT, "compute")
    );

    public static final String CLASS_NAME_POSTFIX = "Shader";
    public static final String BASE_PACKAGE = "core.gen";

    @InputDirectory
    @SkipWhenEmpty
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract DirectoryProperty getShadersDir();

    @OutputDirectory
    public abstract DirectoryProperty getOutputDir();

    @TaskAction
    public void run() throws Throwable {
        var shadersDir = getShadersDir().get();
        var generatedDir = getOutputDir().get();

        generate(shadersDir, generatedDir);
    }

    void generate(Directory shadersDir, Directory generatedDir) throws Throwable {
        var preprocessor = new UniformCollector();
        var shaders = new ObjectArrayList<UniformCollector.PipelineResult>();
        var objectMapper = new ObjectMapper()
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        var shadersDirPath = shadersDir.getAsFile().toPath().toAbsolutePath().normalize();

        var files = listFiles(shadersDirPath);
        var processedShaderNames = new HashSet<String>();
        var shaderOwners = new HashMap<String, Path>();
        var metadataShaderFiles = new HashMap<String, Path>();
        var consumedSourceFiles = new HashSet<Path>();
        var classNameOwners = new HashMap<String, String>();

        // Сначала обрабатываем metadata-файлы: .meta.json имеет приоритет над .json.
        var metadataFiles = files.stream()
                .filter(GLSLPreprocessorTask::isMetadataFile)
                .sorted(Comparator
                        .comparingInt((Path path) -> path.getFileName().toString().endsWith(META_EXT) ? 0 : 1)
                        .thenComparing(path -> relativePath(shadersDirPath, path)))
                .toList();

        for (Path metaFile : metadataFiles) {
            var metaName = metaFile.getFileName().toString();
            var shaderName = removeMetaExt(metaName);
            var metaDir = metaFile.getParent();
            var isStrictMeta = metaName.endsWith(META_EXT);

            var previousMetaFile = metadataShaderFiles.get(shaderName);
            if (previousMetaFile != null && previousMetaFile.getParent().equals(metaDir)) {
                // В одном каталоге .meta.json уже обработал этот шейдер — .json пропускаем.
                continue;
            }

            JsonNode parsed;
            try (var is = Files.newInputStream(metaFile)) {
                parsed = objectMapper.readTree(is);
            } catch (IOException | RuntimeException e) {
                if (isStrictMeta) {
                    throw new IllegalArgumentException(
                            "Invalid metadata JSON in '" + metaFile + "': " + e.getMessage(), e);
                }
                // Обычный .json может быть не метаданными шейдера — пропускаем его.
                continue;
            }
            if (parsed == null || parsed.isMissingNode() || !parsed.isObject()) {
                if (isStrictMeta) {
                    String reason = parsed == null || parsed.isMissingNode()
                            ? "file is empty, expected a JSON object"
                            : "expected a JSON object at the root, got " + parsed.getNodeType();
                    throw new IllegalArgumentException(
                            "Invalid metadata JSON in '" + metaFile + "': " + reason);
                }
                // Обычный .json может быть не метаданными шейдера — пропускаем его.
                continue;
            }
            var node = (ObjectNode) parsed;

            List<Path> sourceFiles;
            try {
                sourceFiles = resolveSourceFiles(shadersDirPath, metaFile, shaderName, node);
            } catch (IllegalArgumentException e) {
                if (isStrictMeta) {
                    throw e;
                }
                // Обычный .json может быть не метаданными шейдера — пропускаем его целиком.
                continue;
            }
            if (sourceFiles.isEmpty()) {
                if (isStrictMeta) {
                    throw new IllegalArgumentException(
                            "No shader sources found for '" + metaFile + "' (shader '" + shaderName
                                    + "'). Supported extensions: " + supportedExtensionsString());
                }
                // Обычный .json может быть не метаданными шейдера — пропускаем его.
                continue;
            }

            if (previousMetaFile != null) {
                throw new IllegalArgumentException(
                        "Duplicate shader name '" + shaderName + "' in metadata files '"
                                + relativePath(shadersDirPath, previousMetaFile) + "' and '"
                                + relativePath(shadersDirPath, metaFile)
                                + "' (different directories)");
            }

            var className = validateAndComputeClassName(shaderName, metaFile);
            registerShaderClassName(classNameOwners, shaderName, className, metaFile);
            processedShaderNames.add(shaderName);
            shaderOwners.put(shaderName, metaDir);
            metadataShaderFiles.put(shaderName, metaFile);
            var sources = new ObjectArrayList<String>();
            for (Path sourceFile : sourceFiles) {
                consumedSourceFiles.add(sourceFile.toAbsolutePath().normalize());
                sources.add(Files.readString(sourceFile));
            }
            shaders.add(preprocessor.processPipeline(shaderName, sources.toArray(String[]::new)));
        }

        // Затем обрабатываем шейдеры без metadata (и файлы, не описанные в metadata).
        var standaloneByName = new TreeMap<String, List<Path>>();
        var standaloneOwners = new HashMap<String, Path>();
        for (Path file : files) {
            if (consumedSourceFiles.contains(file.toAbsolutePath().normalize())) {
                continue;
            }
            if (isMetadataFile(file)) {
                continue;
            }
            var fileName = file.getFileName().toString();
            int extensionIndex = findExtensionIndex(fileName);
            if (extensionIndex == -1) {
                continue;
            }
            var shaderName = stripSuffix(fileName, SHADER_EXTENSIONS.get(extensionIndex).suffix());
            var fileDir = file.getParent();
            if (processedShaderNames.contains(shaderName)) {
                var ownerDir = shaderOwners.get(shaderName);
                if (ownerDir != null && !ownerDir.equals(fileDir)) {
                    var ownerMeta = metadataShaderFiles.get(shaderName);
                    throw new IllegalArgumentException(
                            "Duplicate shader name '" + shaderName + "': file '"
                                    + relativePath(shadersDirPath, file) + "' conflicts with metadata file '"
                                    + relativePath(shadersDirPath, ownerMeta) + "' in another directory");
                }
                continue;
            }
            var existingDir = standaloneOwners.putIfAbsent(shaderName, fileDir);
            if (existingDir != null && !existingDir.equals(fileDir)) {
                var firstFile = standaloneByName.get(shaderName).getFirst();
                throw new IllegalArgumentException(
                        "Duplicate shader name '" + shaderName + "' in files '"
                                + relativePath(shadersDirPath, firstFile) + "' and '"
                                + relativePath(shadersDirPath, file) + "' (different directories)");
            }
            standaloneByName.computeIfAbsent(shaderName, ignored -> new ArrayList<>()).add(file);
        }

        for (var entry : standaloneByName.entrySet()) {
            var shaderName = entry.getKey();
            if (!processedShaderNames.add(shaderName)) {
                continue;
            }
            var sourceFiles = entry.getValue().stream()
                    .sorted(Comparator
                            .comparingInt((Path path) -> findExtensionIndex(path.getFileName().toString()))
                            .thenComparing(path -> relativePath(shadersDirPath, path)))
                    .toList();
            var firstSource = sourceFiles.getFirst();
            var className = validateAndComputeClassName(shaderName, firstSource);
            registerShaderClassName(classNameOwners, shaderName, className, firstSource);

            var sources = new ObjectArrayList<String>();
            for (Path sourceFile : sourceFiles) {
                sources.add(Files.readString(sourceFile));
            }
            shaders.add(preprocessor.processPipeline(shaderName, sources.toArray(String[]::new)));
        }

        generateConstants(generatedDir, shaders);
    }

    private static List<Path> resolveSourceFiles(Path shadersDirPath, Path metaFile, String shaderName, ObjectNode metadata) {
        var result = new LinkedHashSet<Path>();
        var metaDir = metaFile.getParent();
        for (var extension : SHADER_EXTENSIONS) {
            String metaField = extension.metaField();
            JsonNode explicitNode = metaField == null ? null : metadata.get(metaField);
            String explicitFile = null;
            if (explicitNode != null && !explicitNode.isNull()) {
                if (!explicitNode.isTextual()) {
                    throw new IllegalArgumentException(
                            "Metadata field '" + metaField + "' in '" + metaFile
                                    + "' must be a string path, got " + explicitNode.getNodeType());
                }
                String text = explicitNode.asText().trim();
                if (!text.isEmpty()) {
                    explicitFile = text;
                }
            }

            if (explicitFile != null) {
                var resolved = resolveExplicitSource(shadersDirPath, metaDir, explicitFile);
                if (resolved == null) {
                    throw new IllegalArgumentException(
                            "Shader source file '" + explicitFile + "' referenced by metadata '" + metaFile
                                    + "' was not found relative to '" + metaDir + "' or shaders root '"
                                    + shadersDirPath + "'");
                }
                result.add(resolved);
            } else {
                var defaultFile = metaDir.resolve(shaderName + extension.suffix()).normalize();
                if (isAllowedSourceFile(shadersDirPath, defaultFile)) {
                    result.add(defaultFile);
                }
            }
        }
        return List.copyOf(result);
    }

    private static Path resolveExplicitSource(Path shadersDirPath, Path metaDir, String explicitFile) {
        var normalizedExplicit = explicitFile.replace('\\', '/');
        var strippedLeading = stripLeadingSeparators(normalizedExplicit);
        if (!strippedLeading.equals(normalizedExplicit)) {
            // Путь с ведущим разделителем считается строго root-relative:
            // не даём ему провалиться в абсолютный путь файловой системы.
            if (strippedLeading.isEmpty()) {
                return null;
            }
            var rootRelativeFromLeading = shadersDirPath.resolve(strippedLeading).normalize();
            return isAllowedSourceFile(shadersDirPath, rootRelativeFromLeading) ? rootRelativeFromLeading : null;
        }

        var metaRelative = metaDir.resolve(normalizedExplicit).normalize();
        if (isAllowedSourceFile(shadersDirPath, metaRelative)) {
            return metaRelative;
        }
        var rootRelative = shadersDirPath.resolve(normalizedExplicit).normalize();
        if (isAllowedSourceFile(shadersDirPath, rootRelative)) {
            return rootRelative;
        }
        return null;
    }

    private static boolean isAllowedSourceFile(Path shadersDirPath, Path candidate) {
        var root = shadersDirPath.toAbsolutePath().normalize();
        var normalized = candidate.toAbsolutePath().normalize();
        if (!normalized.startsWith(root) || !Files.isRegularFile(normalized)) {
            return false;
        }
        try {
            return normalized.toRealPath().startsWith(root.toRealPath());
        } catch (IOException e) {
            return false;
        }
    }

    private static String stripLeadingSeparators(String path) {
        int index = 0;
        while (index < path.length() && (path.charAt(index) == '/' || path.charAt(index) == '\\')) {
            index++;
        }
        return path.substring(index);
    }

    private static List<Path> listFiles(Path dir) throws IOException {
        try (var stream = Files.walk(dir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(path -> relativePath(dir, path)))
                    .toList();
        }
    }

    private static String relativePath(Path root, Path path) {
        return root.relativize(path).toString().replace('\\', '/');
    }

    private static boolean isMetadataFile(Path path) {
        var fileName = path.getFileName().toString();
        return fileName.endsWith(META_EXT) || fileName.endsWith(JSON_META_EXT);
    }

    private static String removeMetaExt(String fileName) {
        if (fileName.endsWith(META_EXT)) {
            return stripSuffix(fileName, META_EXT);
        }
        return stripSuffix(fileName, JSON_META_EXT);
    }

    private static int findExtensionIndex(String fileName) {
        int bestIndex = -1;
        int bestLength = -1;
        for (int i = 0; i < SHADER_EXTENSIONS.size(); i++) {
            var suffix = SHADER_EXTENSIONS.get(i).suffix();
            if (fileName.endsWith(suffix) && suffix.length() > bestLength) {
                bestIndex = i;
                bestLength = suffix.length();
            }
        }
        return bestIndex;
    }

    private static String stripSuffix(String fileName, String suffix) {
        return fileName.substring(0, fileName.length() - suffix.length());
    }

    private static String supportedExtensionsString() {
        return SHADER_EXTENSIONS.stream()
                .map(ShaderExtension::suffix)
                .reduce((a, b) -> a + ", " + b)
                .orElse("");
    }

    void generateConstants(Directory generatedDir, ObjectArrayList<UniformCollector.PipelineResult> shaders) throws Throwable {
        var packageDir = generatedDir
                .dir(BASE_PACKAGE.replace('.', '/'));

        Files.createDirectories(packageDir.getAsFile().toPath());

        var uniformsFile = packageDir.file("Uniforms.java");
        try (var wr = Files.newBufferedWriter(uniformsFile.getAsFile().toPath())) {
            wr.write("package ");
            wr.write(BASE_PACKAGE);
            wr.write(";\n\n");
            wr.write("public final class Uniforms {\n\tprivate Uniforms() {}\n");
            for (var shader : shaders) {
                if (shader.uniformLocations().isEmpty()) continue;
                String className = computeClassName(shader.shaderName());
                wr.write("\n\tpublic static final class " + className + " {\n");
                wr.write("\t\tprivate " + className + "() {}\n\n");
                // Генерируем константы только для реально объявленных в шейдере
                // uniform (включая фиксированные, если они есть), без подмешивания
                // чужих фиксированных локаций.
                var uniforms = shader.uniformLocations().object2IntEntrySet()
                        .stream()
                        .sorted(Comparator
                                .comparingInt((Object2IntMap.Entry<String> entry) -> entry.getIntValue())
                                .thenComparing(Object2IntMap.Entry::getKey))
                        .toList();
                for (var entry : uniforms) {
                    wr.write(String.format("\t\tpublic static final short %s = %d;\n", entry.getKey(), entry.getIntValue()));
                }
                wr.write("\t}\n");
            }
            wr.write("}\n");
        }

        var bindingsFile = packageDir.file("Bindings.java");
        try (var wr = Files.newBufferedWriter(bindingsFile.getAsFile().toPath())) {
            wr.write("package ");
            wr.write(BASE_PACKAGE);
            wr.write(";\n\n");
            wr.write("public final class Bindings {\n\tprivate Bindings() {}\n");
            for (var shader : shaders) {
                if (shader.bufferBindings().isEmpty()) continue;
                String className = computeClassName(shader.shaderName());
                wr.write("\n\tpublic static final class " + className + " {\n");
                wr.write("\t\tprivate " + className + "() {}\n\n");
                var bindings = shader.bufferBindings().object2IntEntrySet()
                        .stream()
                        .sorted(Comparator
                                .comparingInt((Object2IntMap.Entry<String> entry) -> entry.getIntValue())
                                .thenComparing(Object2IntMap.Entry::getKey))
                        .toList();
                for (var entry : bindings) {
                    wr.write(String.format("\t\tpublic static final int %s = %d;\n", entry.getKey(), entry.getIntValue()));
                }
                wr.write("\t}\n");
            }
            wr.write("}\n");
        }

        var relocationsFile = packageDir.file("UniformRelocations.java");
        try (var wr = Files.newBufferedWriter(relocationsFile.getAsFile().toPath())) {
            wr.write("package ");
            wr.write(BASE_PACKAGE);
            wr.write(";\n\n");
            wr.write("import core.g2d.Shader;\n\n");
            wr.write("import core.g2d.Shader.Uniform;\n\n");
            wr.write("import java.util.Map;\n\n");
            wr.write("public final class UniformRelocations {\n\tprivate UniformRelocations() {}\n");

            wr.write("\n\tpublic static void putUniform(short[] relocationTable, Map<String, Uniform> uniforms, String name, short location) {\n");
            wr.write("\t\tif (uniforms.containsKey(name)) relocationTable[location] = uniforms.get(name).location();\n");
            wr.write("\t}\n");

            wr.write("\n\tpublic static short[] computeTable(Shader shader) {\n");
            wr.write("\t\tvar uniforms = shader.uniforms();\n");
            wr.write("\t\treturn switch (shader.name()) {\n");
            for (var shader : shaders) {
                wr.write("\t\t\tcase ");
                wr.write(enquote(shader.shaderName()));
                wr.write(" -> {\n");
                wr.write("\t\t\t\tvar relocationTable = new short[" + relocationTableSize(shader) + "];\n");
                wr.write("\t\t\t\tjava.util.Arrays.fill(relocationTable, (short) -1);\n");
                var uniforms = shader.uniformLocations().object2IntEntrySet()
                        .stream()
                        .sorted(Map.Entry.comparingByValue())
                        .toList();
                for (var entry : uniforms) {
                    var name = entry.getKey();
                    wr.write(String.format("\t\t\t\tputUniform(relocationTable, uniforms, %s, Uniforms.%s.%s);\n",
                            enquote(name),
                            computeClassName(shader.shaderName()),
                            name));
                }
                wr.write("\t\t\t\tyield relocationTable;\n");
                wr.write("\t\t\t}\n");
            }
            wr.write("\t\t\tdefault -> throw new IllegalArgumentException(");
            wr.write(enquote("Unknown shader with name: '") + " + shader.name() + " + enquote("'"));
            wr.write(");\n");
            wr.write("\t\t};\n");
            wr.write("\t}\n");

            wr.write("}\n");
        }

    }

    private static int relocationTableSize(UniformCollector.PipelineResult shader) {
        if (shader.uniformLocations().isEmpty()) {
            return 0;
        }
        int maxLocation = -1;
        for (int location : shader.uniformLocations().values()) {
            if (location > maxLocation) {
                maxLocation = location;
            }
        }
        return maxLocation + 1;
    }

    private static String enquote(String str) {
        return "\"" + str + "\"";
    }

    private static String validateAndComputeClassName(String shaderName, Path sourceFile) {
        if (shaderName.isEmpty()) {
            throw new IllegalArgumentException("Shader file '" + sourceFile + "' has an empty shader name");
        }
        String className = computeClassName(shaderName);
        if (!isValidJavaIdentifier(className)) {
            throw new IllegalArgumentException(
                    "Shader '" + shaderName + "' from '" + sourceFile
                            + "' produces invalid Java class name '" + className + "'");
        }
        return className;
    }

    private static void registerShaderClassName(Map<String, String> classNameOwners,
                                                String shaderName,
                                                String className,
                                                Path sourceFile) {
        String previousShader = classNameOwners.putIfAbsent(className, shaderName);
        if (previousShader != null && !previousShader.equals(shaderName)) {
            throw new IllegalArgumentException(
                    "Shaders '" + previousShader + "' and '" + shaderName + "' (file '" + sourceFile
                            + "') produce the same generated class name '" + className + "'");
        }
    }

    private static boolean isValidJavaIdentifier(String value) {
        if (value.isEmpty()) {
            return false;
        }
        int index = 0;
        while (index < value.length()) {
            int codePoint = value.codePointAt(index);
            boolean valid = index == 0
                    ? Character.isJavaIdentifierStart(codePoint)
                    : Character.isJavaIdentifierPart(codePoint);
            if (!valid) {
                return false;
            }
            index += Character.charCount(codePoint);
        }
        return true;
    }

    private static String computeClassName(String shaderName) {
        StringBuilder camelName = new StringBuilder(shaderName);
        if (Character.isLowerCase(shaderName.charAt(0))) {
            camelName.setCharAt(0, Character.toUpperCase(shaderName.charAt(0)));
        }
        camelName.append(CLASS_NAME_POSTFIX);
        return camelName.toString();
    }
}
