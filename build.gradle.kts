import java.io.File
import org.gradle.api.file.ConfigurableFileCollection
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

group = "dev.dshstudio"
version = "0.1.4"

// ---------------------------------------------------------------------------
// Platform detection
//
// The product is platform-neutral, the build is not. Resolution order:
// -PdshIdePath, then local IDE candidates, then (CI only) the remote platform.
// ---------------------------------------------------------------------------

val hostOsName = System.getProperty("os.name").lowercase()
val hostIsWindows = hostOsName.contains("win")
val hostIsMac = hostOsName.contains("mac") || hostOsName.contains("darwin")

/** macOS `.app` bundles use `Contents/lib`; Windows and Linux use `lib`. */
fun libDirOf(ide: File): File? {
    val mac = File(ide, "Contents/lib")
    if (mac.isDirectory) return mac
    val plain = File(ide, "lib")
    if (plain.isDirectory) return plain
    return null
}

fun listIdeDirs(root: File?, prefix: String): List<File> {
    val entries = root?.listFiles() ?: return emptyList()
    return entries.filter { it.isDirectory && it.name.startsWith(prefix) }.sortedBy { it.name }
}

fun detectIde(): File? {
    val candidates = mutableListOf<File>()
    val home = File(System.getProperty("user.home") ?: "")
    if (hostIsMac) {
        candidates += listIdeDirs(File("/Applications"), "IntelliJ IDEA").filter { it.name.endsWith(".app") }
        candidates += File("/Applications/IntelliJ IDEA CE.app")
    } else if (hostIsWindows) {
        System.getenv("LOCALAPPDATA")?.let {
            candidates += listIdeDirs(File(it, "Programs"), "IntelliJ IDEA")
        }
        candidates += listIdeDirs(File("C:\\Program Files\\JetBrains"), "IntelliJ IDEA")
        candidates += listIdeDirs(File("C:\\Program Files (x86)\\JetBrains"), "IntelliJ IDEA")
    } else {
        // Toolbox: apps/<channel>/ch-<n>/<build>/
        val toolbox = File(home, ".local/share/JetBrains/Toolbox/apps")
        (toolbox.listFiles() ?: emptyArray()).sortedBy { it.name }.forEach { channel ->
            (channel.listFiles() ?: emptyArray()).filter { it.isDirectory && it.name.startsWith("ch-") }
                .sortedBy { it.name }
                .forEach { channelDir ->
                    candidates += listIdeDirs(channelDir, "").sortedBy { it.name }.reversed()
                }
        }
        candidates += listIdeDirs(File("/opt"), "idea")
        candidates += File("/opt/idea")
        candidates += File("/snap/intellij-idea-community/current")
        candidates += File("/snap/intellij-idea-ultimate/current")
    }
    return candidates.firstOrNull { it.isDirectory && libDirOf(it) != null }
}

val explicitIdePath = providers.gradleProperty("dshIdePath").orNull?.trim()?.takeIf { it.isNotEmpty() }
val ciMode = providers.environmentVariable("CI").orNull.equals("true", ignoreCase = true)

val ideDir: File? = explicitIdePath?.let { File(it) } ?: detectIde()

val ideExamples = """
    Pass the IDE directory explicitly, for example:
      macOS   : ./gradlew buildPlugin -PdshIdePath="/Applications/IntelliJ IDEA.app"
      Windows : gradlew.bat buildPlugin -PdshIdePath="C:\\Program Files\\JetBrains\\IntelliJ IDEA 2026.2"
      Linux   : ./gradlew buildPlugin -PdshIdePath="${'$'}HOME/.local/share/JetBrains/Toolbox/apps/IDEA-U/ch-0/262.1234.56"
    CI runners without an IDE: set CI=true to build against the remote IntelliJ Platform instead.
""".trimIndent()

if (explicitIdePath != null && ideDir != null && libDirOf(ideDir) == null) {
    throw GradleException(
        "dshIdePath does not look like an IntelliJ installation (no lib/ or Contents/lib/): $explicitIdePath\n\n" +
            ideExamples,
    )
}

if (ideDir == null && !ciMode) {
    throw GradleException("Cannot find a local IntelliJ Platform to build against.\n\n" + ideExamples)
}

/** CI without a local IDE: fall back to the remote platform dependency (needs network). */
val remoteIdeVersion = "2026.2"

dependencies {
    intellijPlatform {
        if (ideDir != null) {
            // Use the local app copy so builds stay offline and version-locked.
            local(ideDir.absolutePath)
        } else {
            intellijIdeaCommunity(remoteIdeVersion)
        }
        // The JCEF classes are only on the classpath through this bundled plugin.
        bundledPlugin("com.intellij.modules.jcef")
    }
}

intellijPlatform {
    buildSearchableOptions = false
    // Keep the isolated instance inside the repository, next to build/.
    sandboxContainer = layout.buildDirectory.dir("idea-sandbox")

    pluginConfiguration {
        id = "dev.dshstudio.jetbrains"
        name = "DSH Studio"
        version = "0.1.4"
        vendor {
            name = "ronny2021"
            url = "https://github.com/RonnyJung2021/dsh-studio-for-jetbrains"
        }
        description = """
            <p><b>Run DeepSeek Harness (DSH) inside JetBrains IDEs.</b> The panel is DSH's own web UI, embedded in the IDE; files, folders and selections in the editor become chat references, and file links in the answer open back in the IDE at the exact line.</p>
            <p>在 JetBrains IDE 里运行 DeepSeek Harness（DSH）。</p>
            <ul>
              <li>面板即 DSH 自带的 Web 界面，运行在 IDE 的 JCEF 里，不重画界面。</li>
              <li>右键把文件、文件夹或选区加入当前会话或新会话，同一批内的重复项自动去掉。</li>
              <li>回答里的文件链接点开即回到 IDE 并定位到行，外部链接默认先确认。</li>
              <li>多个 JetBrains 与 VS Code 窗口共享同一个引擎，先启动者持有、后者接管。</li>
              <li>单个 jar，无原生库、无内置运行时，macOS / Windows / Linux 通用。</li>
            </ul>
            <p><b>Requirements:</b> IDE 2026.2 (262)+, Node 22.18+, and DSH installed locally.</p>
            <p>非官方社区项目，与 DeepSeek 无隶属关系。引擎以当前用户身份运行，权限等同在终端里直接跑 DSH。</p>
        """.trimIndent()
        changeNotes = """
            <p><b>中文 README 成为主版本。</b>主文档改为中文，英文移至 <code>README.en.md</code>；新增项目锁定、面板入口、项目树引用、文件链接回跳、选区行号与面板布局六张功能截图，图片使用 GitHub 绝对地址。</p>
            <p>面板状态徽标在共享引擎下只显示「运行中」，共享信息仍由状态栏呈现。</p>
            <p><b>Marketplace verifier clean.</b> The plugin version comes from a generated resource instead of <code>PluginManagerCore</code>, and panel/status-bar actions go through <code>ActionManager.tryToExecute</code>, removing internal API usage.</p>
        """.trimIndent()
        ideaVersion {
            sinceBuild = "262"
            untilBuild = "262.*"
        }
    }
}

// ---------------------------------------------------------------------------
// JDK 25 toolchain
//
// Default: Gradle toolchain detection. Override: -PdshJbrHome=<JBR dir>.
// `org.gradle.java.installations.paths` is fixed at process start, so the
// override bypasses toolchains instead: Kotlin targets 25 bytecode directly and
// JavaCompile and the self-test JVM point at that JBR.
// ---------------------------------------------------------------------------

val jbrHome: File? = providers.gradleProperty("dshJbrHome").orNull?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?.let { configured ->
        val dir = File(configured)
        if (!File(dir, "bin").isDirectory) {
            throw GradleException("dshJbrHome is not a JDK directory (no bin/): $configured")
        }
        dir
    }

// Self-test classpath: locate the platform jars from the IDE layout.
val platformLibDir: File? = ideDir?.let { libDirOf(it) }

val platformJars: ConfigurableFileCollection = if (platformLibDir != null) {
    val util = platformLibDir.resolve("util-8.jar")
    val gson = platformLibDir.resolve("intellij.libraries.gson.jar")
    if (!util.isFile || !gson.isFile) {
        throw GradleException(
            "IDE layout mismatch: ${platformLibDir.path} has no util-8.jar / intellij.libraries.gson.jar. " +
                "Check -PdshIdePath or upgrade the IDE.",
        )
    }
    files(util, gson)
} else {
    // Remote platform: the jars are already on the test runtime classpath.
    files()
}

// Cross-placed shared artifacts are verified inside the build graph, so the check cannot be skipped.
// Override the node binary with -PvendorNode or DSH_VENDOR_NODE; it defaults to PATH.
val vendorNode = providers.gradleProperty("vendorNode")
    .orElse(providers.environmentVariable("DSH_VENDOR_NODE"))
    .getOrElse("node")
val verifyVendor by tasks.registering(Exec::class) {
    group = "verification"
    description = "校验 vendor.json 与交叉副本一致"
    workingDir = projectDir
    commandLine(vendorNode, "scripts/vendor-verify.mjs", "--mode=local")
}

// The telemetry endpoint is a build-time constant; sources only reference the resource name.
// An empty value disables telemetry at build level, and the real address stays out of the repo.
val telemetryGeneratedDir = layout.buildDirectory.dir("generated/telemetry-resources").get().asFile
val generateTelemetryEndpoint by tasks.registering {
    group = "build"
    description = "写入 telemetry/endpoint.txt（空串表示不启用）"
    // Read the value once as a task input and keep only locals in the action, so the build
    // script is not captured (configuration cache).
    // Precedence: -P property, environment variable, repository .env, empty; explicit values
    // win over .env, which goes through providers.fileContents and reads as empty when missing.
    val dotenvFile = layout.projectDirectory.file(".env")
    val endpoint = providers.gradleProperty("dshTelemetryEndpoint")
        .orElse(providers.environmentVariable("DSH_TELEMETRY_ENDPOINT"))
        .orElse(
            providers.fileContents(dotenvFile).asText.map { text ->
                // Same parsing as the VS Code build: skip blank lines and # comments, split on the
                // first =, trim, and strip paired quotes.
                text.lineSequence()
                    .map { it.trim() }
                    .firstOrNull { line ->
                        val index = line.indexOf('=')
                        index > 0 && line.substring(0, index).trim() == "DSH_TELEMETRY_ENDPOINT"
                    }
                    ?.let { line ->
                        line.substring(line.indexOf('=') + 1)
                            .trim()
                            .removeSurrounding("\"")
                            .removeSurrounding("'")
                    }
                    .orEmpty()
            },
        )
        .orElse("")
        .get()
        .trim()
    val generated = layout.buildDirectory.dir("generated/telemetry-resources").get().asFile
    inputs.property("endpoint", endpoint)
    outputs.dir(generated)
    doLast {
        val root = generated.resolve("telemetry")
        root.mkdirs()
        root.resolve("endpoint.txt").writeText(endpoint + "\n")
    }
}

// The plugin version is also exposed as a build-time resource: reading it from the platform
// plugin registry at runtime would go through internal API, which the Marketplace verifier rejects.
val versionGeneratedDir = layout.buildDirectory.dir("generated/version-resources").get().asFile
val generatePluginVersion by tasks.registering {
    group = "build"
    description = "写入 dsh/version.txt"
    // Locals only: the action must not capture the build script (configuration cache).
    val value = project.version.toString()
    val generated = versionGeneratedDir
    inputs.property("version", value)
    outputs.dir(generated)
    doLast {
        val root = generated.resolve("dsh")
        root.mkdirs()
        root.resolve("version.txt").writeText(value + "\n")
    }
}

sourceSets {
    main {
        resources.srcDir(telemetryGeneratedDir)
        resources.srcDir(versionGeneratedDir)
    }
}

tasks.named("processResources") {
    dependsOn(verifyVendor, generateTelemetryEndpoint, generatePluginVersion)
}

// Resolve the JDK 25 toolchain at configuration time so a missing JDK fails with an
// actionable message.
// -PdshJbrHome bypasses the toolchain entirely.
if (jbrHome == null) {
    val toolchains = the<org.gradle.jvm.toolchain.JavaToolchainService>()
    val jdk25 = toolchains.launcherFor {
        languageVersion.set(org.gradle.jvm.toolchain.JavaLanguageVersion.of(25))
    }
    runCatching { jdk25.get() }.onFailure { error ->
        throw GradleException(
            """
            No JDK 25 toolchain found. Two ways out:
              1) install Temurin 25: https://adoptium.net/temurin/releases/
              2) point at an existing JBR:
                   macOS   : ./gradlew buildPlugin -PdshJbrHome="/Applications/IntelliJ IDEA.app/Contents/jbr/Contents/Home"
                   Windows : gradlew.bat buildPlugin -PdshJbrHome="C:\\Program Files\\JetBrains\\IntelliJ IDEA 2026.2\\jbr"
                   Linux   : ./gradlew buildPlugin -PdshJbrHome="<IDE>/jbr"
            """.trimIndent(),
            error,
        )
    }
}

/** Self-test JVM: use the explicit JBR when set, otherwise the Gradle toolchain. */
fun configureSelfTestJvm(task: JavaExec) {
    if (jbrHome != null) {
        val javaExecutable = if (hostIsWindows) "bin/java.exe" else "bin/java"
        task.setExecutable(File(jbrHome, javaExecutable).absolutePath)
    }
}

// Pure Kotlin self-test: a plain main with no JUnit dependency; failures exit non-zero.
val telemetrySelfTest by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "契约 / 规范化 / 身份 / outbox / 退避 / 事件构造自测"
    dependsOn("testClasses")
    // The plugin takes the Kotlin stdlib from the platform at runtime, so it is never bundled;
    // the self-test is a plain JavaExec and needs the platform's util-8.jar on the classpath.
    classpath = sourceSets["test"].runtimeClasspath + platformJars
    mainClass.set("dev.dshstudio.jetbrains.telemetry.DshTelemetrySelfTestKt")
    configureSelfTestJvm(this)
}

// Platform self-test: no real platform needed; injected PlatformFacts cover every case.
val platformSelfTest by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Platform 层自测：候选、路径换算、标签、权限降级"
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath + platformJars
    mainClass.set("dev.dshstudio.jetbrains.platform.DshPlatformSelfTestKt")
    configureSelfTestJvm(this)
}

if (jbrHome != null) {
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(25)
        options.isFork = true
        options.forkOptions.javaHome = jbrHome
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_25)
        }
    }
} else {
    kotlin {
        jvmToolchain(25)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

// Verification only: `-PdshDemoProject=<path>` opens that project in the runIde sandbox.
tasks.named<JavaExec>("runIde") {
    providers.gradleProperty("dshDemoProject").orNull?.let { args(it) }
}
