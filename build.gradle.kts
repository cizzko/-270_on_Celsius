import groovy.json.JsonSlurper
import core.gen.glsl.GLSLPreprocessorTask;

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

plugins {
    java
    id("org.beryx.jlink") version "4.0.2"
    id("com.github.ben-manes.versions") version "0.67.0"
}

val MAIN_CLASS  = "core.Main"
val MAIN_MODULE = "core.main"

val generateUniforms = tasks.register<GLSLPreprocessorTask>("generateUniforms") {
    shadersDir.set(layout.projectDirectory.dir("src/assets/shaders"))
    outputDir.set(layout.buildDirectory.dir("generated/sources/generated/java/main"))
}

sourceSets {
    main {
        java {
            srcDir("src/main")
            srcDir(generateUniforms.flatMap { it.outputDir })
        }
        resources {
            srcDir("src/assets")
        }
    }

    create("tools") {
        java {
            srcDir("src/tools")
        }
        compileClasspath += sourceSets["main"].output
        runtimeClasspath += sourceSets["main"].output
    }
}

tasks.named<JavaCompile>("compileToolsJava") {
    dependsOn(tasks.compileJava)
}

val syncTranslation = tasks.register<JavaExec>("syncTranslation") {
    mustRunAfter(tasks.classes)
    classpath = sourceSets["tools"].runtimeClasspath + sourceSets["main"].output

    workingDir = rootDir
    mainClass = "core.tool.lang.TranslationProcessor"
}

val genAtlas = tasks.register<JavaExec>("genAtlas") {
    mustRunAfter(tasks.classes)
    classpath = sourceSets["tools"].runtimeClasspath + sourceSets["main"].output

    workingDir = rootDir
    mainClass = "core.tool.AtlasGenerator"
}

// феерически не работает
// tasks.clean {
//     val assetsDir = layout.projectDirectory.dir("src/assets");
//     delete(assetsDir.files("sprites.atlas", "sprites.atlas.hash", "sprites.atlas.meta"))
// }

tasks.classes {
    finalizedBy(genAtlas)
    dependsOn(generateUniforms)
}

val lwjglVersion = "3.4.3"
val lwjglNatives = Pair(
    System.getProperty("os.name")!!,
    System.getProperty("os.arch")!!
).let { (name, arch) ->
    when {
        arrayOf("Linux", "FreeBSD", "SunOS", "Unit").any { name.startsWith(it) } ->
            if (arrayOf("arm", "aarch64").any { arch.startsWith(it) })
                "natives-linux${if (arch.contains("64") || arch.startsWith("armv8")) "-arm64" else "-arm32"}"
            else
                "natives-linux"
        arrayOf("Windows").any { name.startsWith(it) }                           ->
            if (arch.contains("64"))
                "natives-windows${if (arch.startsWith("aarch64")) "-arm64" else ""}"
            else
                "natives-windows-x86"
        arrayOf("Mac OS X", "Darwin").any { name.startsWith(it) }                ->
            if (arch.startsWith("aarch64") || arch.startsWith("armv8"))
                "natives-macos-arm64"
            else
                "natives-macos"
        else -> throw Error("Unrecognized or unsupported platform. Please set \"lwjglNatives\" manually")
    }
}

repositories {
    mavenCentral()
}

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.add("-parameters")
    options.compilerArgs.add("-g")
    options.isDebug = true
    options.encoding = "UTF-8"
    options.release = 26
}

java {
    toolchain {
        val minVersion = 26 // минимальные требования
        val preferred = 26  // проверено

        val current = JavaLanguageVersion.current().asInt()

        // Суть в том, чтобы версия java была >=minVersion
        val target = when {
            current >= preferred -> current
            current >= minVersion -> current
            else -> preferred
        }

        languageVersion = JavaLanguageVersion.of(target)
    }
}

configurations["toolsImplementation"].extendsFrom(configurations["implementation"])

dependencies {
    implementation("org.jctools:jctools-core:4.0.7")
    implementation("it.unimi.dsi:fastutil:8.5.19")
    implementation("org.apache.logging.log4j:log4j-api:3.0.0-beta2")
    implementation("org.apache.logging.log4j:log4j-core:3.0.0-beta2")
    implementation("org.apache.logging.log4j:log4j-iostreams:3.0.0-beta2")

    implementation("com.fasterxml.jackson.core:jackson-databind:2.22.4")
    implementation("org.jetbrains:annotations:26.1.0")

    val asmVersion = "9.11.1"
    "toolsImplementation"("org.ow2.asm:asm:$asmVersion")
    "toolsImplementation"("org.ow2.asm:asm-tree:$asmVersion")
    "toolsImplementation"("org.ow2.asm:asm-analysis:$asmVersion")

    implementation(platform("org.lwjgl:lwjgl-bom:$lwjglVersion"))
    implementation("org.lwjgl:lwjgl")
    implementation("org.lwjgl:lwjgl-glfw")
    implementation("org.lwjgl:lwjgl-opengl")
    implementation("org.lwjgl:lwjgl-jemalloc")
    implementation("org.lwjgl:lwjgl-openal")

    runtimeOnly("org.lwjgl:lwjgl:$lwjglVersion:$lwjglNatives")
    runtimeOnly("org.lwjgl:lwjgl-glfw:$lwjglVersion:$lwjglNatives")
    runtimeOnly("org.lwjgl:lwjgl-opengl:$lwjglVersion:$lwjglNatives")
    runtimeOnly("org.lwjgl:lwjgl-jemalloc:$lwjglVersion:$lwjglNatives")
    runtimeOnly("org.lwjgl:lwjgl-openal:$lwjglVersion:$lwjglNatives")

    testImplementation("org.junit.jupiter:junit-jupiter:5.7.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

val extractNatives = tasks.register<Copy>("extractNatives") {
    from(configurations.runtimeClasspath.get().filter { it.name.contains("natives") }.map { zipTree(it) })
    into(layout.buildDirectory.dir("natives"))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

application {
    mainClass  = MAIN_CLASS
    mainModule = MAIN_MODULE
}

jlink {
    mainClass = MAIN_CLASS
    moduleName = MAIN_MODULE
    mergedModuleName = "core.libs.merged"
    mergedModuleJarName = "core-libs-merged"

    enableCds()
    mergedModule {
        version = "1.0.0"
    }
    options.addAll(listOf(
        "--no-header-files",
        "--no-man-pages",
    ))
    if (System.getProperty("os.name")!!.startsWith("Linux")) {
        options.add("--strip-native-debug-symbols")
        options.add("exclude-debuginfo-files");
    }

    launcher {
        name = "celsius"
        args = applyAppArgs()
        jvmArgs = applyJvmArgs(true)
    }
    jpackage {
        args = applyAppArgs()
        jvmArgs = applyJvmArgs(true) + mutableListOf("-Dorg.lwjgl.librarypath=\$APPDIR")
    }
}

fun applyAppArgs(): List<String> {
    return listOf(
        "--packaged"
    )
}

fun applyJvmArgs(aotCache: Boolean): List<String> {
    val jvmArgs: MutableList<String> = mutableListOf()
    jvmArgs.add("-XX:-OmitStackTraceInFastThrow")
    if (System.getProperty("os.name")!!.startsWith("Darwin") || System.getProperty("os.name")!!.startsWith("Mac OS X")) {
        jvmArgs.add("-XstartOnFirstThread")
    }
    jvmArgs.add("-XX:+UseZGC")
    jvmArgs.add("-XX:+UseCompactObjectHeaders")
    if (aotCache)
        jvmArgs.add("-XX:AOTCacheOutput=app.aot")
    jvmArgs.add("--enable-native-access=org.lwjgl.opengl")
    jvmArgs.add("--enable-native-access=org.lwjgl")
    jvmArgs.add("--enable-native-access=core.main")
    return jvmArgs
}

tasks.jar {
    exclude("sprites.atlas.hash")
    includeEmptyDirs = false
    duplicatesStrategy = DuplicatesStrategy.FAIL
    isReproducibleFileOrder = true

    doFirst {
        @Suppress("UNCHECKED_CAST")
        val json = JsonSlurper().parse(layout.projectDirectory.file("src/assets/sprites.atlas.hash").asFile) as Map<String, String>
        excludes.addAll(json.keys)
    }
}

tasks.run {
    dependsOn(extractNatives)
    jvmArguments.addAll(applyJvmArgs(false))
    systemProperty("org.lwjgl.librarypath", layout.buildDirectory.dir("natives").get().asFile.absolutePath)

    if (System.getProperty("os.name")?.contains("Linux") == true && System.getenv("XDG_SESSION_TYPE") == "wayland") {
        val isBadDriver = providers
            .exec {  commandLine("sh", "-c", "glxinfo | grep 'OpenGL vendor' || echo 'unknown'")  }
            .standardOutput.asText
            .map { it.contains("NVIDIA") }

        if (isBadDriver.get()) {
            environment("__GL_THREADED_OPTIMIZATIONS", "0")
        }
    }

//    для профайлинга
    jvmArguments.add("-XX:+UnlockDiagnosticVMOptions");
    jvmArguments.add("-XX:+DebugNonSafepoints")
    jvmArguments.add("-XX:+PreserveFramePointer")
//    jvmArguments.add("-XX:+ShowHiddenFrames")
//    jvmArguments.add("-XX:TieredStopAtLevel=4")
//    jvmArguments.add("-Xcomp")

    jvmArguments.add("-ea:core.main")
// экспериментируем как бы
//    jvmArguments.add("-XX:+UseShenandoahGC")
//    jvmArguments.add("-XX:ShenandoahGCMode=generational")

    val mainSourceSet = project.sourceSets["main"]
    val runtimeFiles = configurations.runtimeClasspath.get().files
    val nativeJars = runtimeFiles.filter { it.name.contains("natives") }
    val moduleJars = runtimeFiles.filter { !it.name.contains("natives") }

    classpath = files(nativeJars)

    jvmArgumentProviders.add {
        val modulePath = moduleJars.joinToString(File.pathSeparator) { it.absolutePath }
        listOf(
            "--module-path", modulePath,
            "--patch-module", "${mainModule.get()}=${mainSourceSet.output.resourcesDir}"
        )
    }
}

val copyNativesToJpackage = tasks.register("copyNativesToJpackage") {
    dependsOn(extractNatives)
    doLast {
        val nativesDir = layout.buildDirectory.dir("natives").get().asFile
        val jpackageDir = layout.buildDirectory.dir("jpackage").get().asFile
        if (!nativesDir.isDirectory) {
            throw GradleException("Native libraries directory $nativesDir does not exist; extractNatives must run first")
        }

        // Каталог с celsius.cfg — это $APPDIR, на который ссылается -Dorg.lwjgl.librarypath в конфиге.
        // Раскладка зависит от платформы: Windows — jpackage/celsius/app, Linux — jpackage/celsius/lib/app,
        // жёсткий app/ вне Windows указывает в никуда.
        val appDir = if (jpackageDir.isDirectory) {
            Files.walk(jpackageDir.toPath()).use { stream ->
                stream.filter { it.fileName.toString() == "celsius.cfg" }.findFirst().orElse(null)?.parent
            }
        } else {
            null
        }

        if (appDir == null) {
            logger.warn("copyNativesToJpackage: celsius.cfg not found under $jpackageDir, skipping (run jpackageImage first)")
        } else {
            // extractNatives распаковывает нативы только хост-платформы (lwjglNatives выше)
            // в build/natives/<os>/<arch>/org/lwjgl/**, поэтому windows/x64 здесь неверен вне Windows.
            // Копируем плоско рядом с cfg: LWJGL с librarypath=$APPDIR ищет сначала bundled-путь
            // (<os>/<arch>/org/lwjgl/<lib>), потом просто <APPDIR>/<lib>.
            Files.walk(nativesDir.toPath()).use { stream ->
                val copied = stream
                    .filter { Files.isRegularFile(it) }
                    .filter { file ->
                        val name = file.fileName.toString()
                        val isNative = name.endsWith(".dll") || name.endsWith(".dylib") ||
                            name.endsWith(".so") || name.contains(".so.")
                        isNative && file.none { it.toString() == "META-INF" }
                    }
                    .map { lib: Path ->
                        Files.copy(lib, appDir.resolve(lib.fileName.toString()), StandardCopyOption.REPLACE_EXISTING)
                        lib.fileName.toString()
                    }
                    .toList()
                if (copied.isEmpty()) {
                    throw GradleException("No native libraries (.dll/.so/.dylib) found under $nativesDir")
                }
                logger.lifecycle("copyNativesToJpackage: copied ${copied.size} natives to $appDir: $copied")
            }
        }
    }
}

tasks.jpackageImage {
    dependsOn(tasks.createDelegatingModules)
    finalizedBy(copyNativesToJpackage)
}

tasks.test {
    useJUnitPlatform()

    testLogging {
        events("passed")
    }
}

tasks.register<JavaExec>("precisionBenchmark") {
    group = "verification"
    description = "GPU/CPU benchmark: float vs precise float vs double vs cpu float arithmetic throughput"
    dependsOn(tasks.classes, tasks.named("compileToolsJava"))
    classpath = sourceSets["main"].runtimeClasspath + sourceSets["tools"].output
    mainClass = "core.tool.PrecisionBenchmark"
    workingDir = rootDir
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

tasks.register<JavaExec>("runTemperatureDebug") {
    group = "verification"
    description = "TemperatureMap simulator (CPU by default, --gpu for GPU host): synthetic or real-world dump (--scenario real), mp4/PNG or realtime --window via -PdebugArgs"
    dependsOn(tasks.classes)
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "core.World.TemperatureMapDebug"
    workingDir = rootDir
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    providers.gradleProperty("debugHeap").orNull?.takeIf { it.isNotBlank() }?.let { jvmArgs("-Xmx$it") }
    val debugArgs = providers.gradleProperty("debugArgs").orNull
    if (!debugArgs.isNullOrBlank()) {
        args(debugArgs.trim().split(Regex("\\s+")))
    }
}
