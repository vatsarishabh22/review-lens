import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    kotlin("jvm") version "2.3.21"
    id("org.jetbrains.intellij.platform") version "2.19.0"
}

group = "io.github.vatsarishabh22"
// One version for the build; a release passes its tag (-PpluginVersion=1.2.0)
version = providers.gradleProperty("pluginVersion").get()

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
        intellijDependencies()
    }
}

dependencies {
    intellijPlatform {
        // Built against IntelliJ IDEA, the one IDE with Java and Kotlin, plus the Python plugin PyCharm bundles: the
        // impact map reads all three languages. At runtime each language is an optional dependency (plugin.xml).
        intellijIdeaUltimate(providers.gradleProperty("platformVersion").get())
        bundledPlugins("com.intellij.java", "org.jetbrains.kotlin")
        plugin("PythonCore", providers.gradleProperty("pythonCoreVersion").get())
        bundledModule("intellij.platform.vcs.impl") // SimpleLocalLineStatusTracker for the review gutter
        bundledModule("intellij.platform.vcs.dvcs") // Repository, which the IDE's Push window reads
        bundledModule("intellij.platform.vcs.dvcs.impl") // VcsRepositoryManager, which has them
        pluginVerifier()
        testFramework(TestFrameworkType.Platform) // real PSI for the impact map's language tests
        testFramework(TestFrameworkType.Plugin.Java) // a mock JDK, so Java and Kotlin references resolve in those tests
    }
    testImplementation("junit:junit:4.13.2")
}

/** CI's test log: a bar with the share done, the time so far and about how long is left, twice a minute. Colours only, as Windows' log garbles block characters. */
class TestProgress(private val tests: File, private val part: String?) : TestListener {
    private var done = 0; private var weighed = 0; private var weight = 0; private var failed = 0; private var began = 0L; private var said = 0L; private var first = 0L; private var firstWeight = 0

    // ponytail: one of LostRaceTest's tests takes about as long as 5 others (8 on Windows, but 5 gave the nearest time left on two real runs)
    private fun weightOf(name: String) = if (name.endsWith("LostRaceTest")) 5 else 1

    override fun beforeSuite(suite: TestDescriptor) {
        if (suite.parent != null) return
        began = System.nanoTime(); said = began
        tests.walk().filter { it.extension == "kt" }.forEach { f ->
            // the cases made from spec/cases are more than the source shows: 2 in 100, so 99% waits for the last
            val n = Regex("""^\s*(@Test\b|fun `?test)""", RegexOption.MULTILINE).findAll(f.readText()).count()
            val lost = f.nameWithoutExtension == "LostRaceTest"
            weight += when { part == null -> n * weightOf(f.nameWithoutExtension); lost == (part == "others") -> 0; lost -> n * weightOf(f.nameWithoutExtension) / part.substringAfter(" of ").toInt(); else -> n }
        }
    }
    override fun beforeTest(test: TestDescriptor) = Unit
    override fun afterTest(test: TestDescriptor, result: TestResult) {
        done++; weighed += weightOf(test.className.orEmpty()); if (done == 1) { first = System.nanoTime(); firstWeight = weighed }
        if (result.resultType == TestResult.ResultType.FAILURE) failed++
        if (System.nanoTime() - said >= 30_000_000_000) { said = System.nanoTime(); say((weighed * 100 / weight.coerceAtLeast(1)).coerceAtMost(99), test.className.orEmpty().substringAfterLast('.')) }
    }
    override fun afterSuite(suite: TestDescriptor, result: TestResult) { if (suite.parent == null) say(100, "finished") }

    private fun say(percent: Int, at: String) {
        val esc = "\u001b["; val spent = (System.nanoTime() - began) / 1_000_000_000
        // from the first test done on: the test IDE's own start, up to minutes, is no test's time
        val left = (System.nanoTime() - first) / 1_000_000_000 * (weight - weighed).coerceAtLeast(0) / (weighed - firstWeight).coerceAtLeast(1)
        val eta = when { percent == 100 -> ""; percent < 10 -> " | time left: soon"; left < 60 -> " | under 1 min left"; else -> " | about ${(left + 30) / 60} min left" }
        val bar = "$esc${if (failed > 0) 41 else 42}m${" ".repeat(percent * 30 / 100)}${esc}100m${" ".repeat(30 - percent * 30 / 100)}${esc}0m"
        println("$bar ${esc}1m${"%3d".format(percent)}%${esc}0m | $done tests | ${spent / 60}m ${"%02d".format(spent % 60)}s$eta | ${esc}36m$at${esc}0m${if (failed > 0) " | ${esc}31m$failed failed${esc}0m" else ""}")
    }
}

// Compile with PyCharm's bundled JBR 25 (no separate JDK needed) but emit Java 21 bytecode, the 2026.1 minimum.
java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }
tasks.withType<JavaCompile> { options.release = 21 }
// SpecFixturesTest reads the editors' shared state examples; a fixture change must re-run it
tasks.test { inputs.dir("../spec") } // the fixtures and the cases the suites run: an edit there alone re-runs the tests
tasks.test {
    // CI on Windows runs the tests on several machines at once: LostRaceTest, most of the time, in parts ("2 of 3", it picks its own tests), and "others"
    val part = providers.environmentVariable("TEST_PART").orNull
    if (part != null) filter { if (part == "others") excludeTestsMatching("*.LostRaceTest") else includeTestsMatching("*.LostRaceTest") }
    if (providers.environmentVariable("CI").isPresent) {
        // WslTest is one test: it says its own steps
        if (providers.environmentVariable("REVIEW_LENS_WSL").isPresent) testLogging.showStandardStreams = true
        else addTestListener(TestProgress(file("src/test/kotlin"), part))
    }
}
// spec/code-files.json is the editors' shared list of which files are code; the plugin ships it as /spec/code-files.json
tasks.processResources { from("../spec") { include("code-files.json"); into("spec") } }
tasks.withType<KotlinCompile> {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
        // use the platform interfaces' own default methods: no compiler-made bridges, which the Plugin Verifier reports
        // as our overriding deprecated and experimental APIs (isApplicable, getAnchor, manage, getPresentation(type), …)
        jvmDefault = JvmDefaultMode.NO_COMPATIBILITY
        freeCompilerArgs.add("-Xjdk-release=21")
    }
}

intellijPlatform {
    buildSearchableOptions = false
    pluginConfiguration { ideaVersion { sinceBuild = "261" } }
    // JetBrains' compatibility check, against the IDEs the README promises
    pluginVerification {
        // its defaults, and deprecated calls: 0.2.0 went out with one, as the check only warned
        failureLevel = listOf(FailureLevel.COMPATIBILITY_PROBLEMS, FailureLevel.INTERNAL_API_USAGES, FailureLevel.OVERRIDE_ONLY_API_USAGES, FailureLevel.DEPRECATED_API_USAGES)
        // verifyIdes in gradle.properties; CI runs one per job (-PverifyIdes=IU:2026.2.3), since all of them overflow a runner's disk
        ides {
            providers.gradleProperty("verifyIdes").get().split(",").forEach {
                val (code, version) = it.trim().split(":")
                create(IntelliJPlatformType.fromCode(code), version)
            }
        }
    }
    // Marketplace release: read from CI secrets, unused until the Marketplace account exists
    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }
    publishing { token = providers.environmentVariable("PUBLISH_TOKEN") }
}

// Dev only: a sandbox with JetBrains' Robot Server on :8082, so UI can be screenshotted and driven while building.
intellijPlatformTesting {
    runIde {
        register("runIdeForUiTests") {
            // The sandbox stays the installed PyCharm, the IDE the screenshots and the prototype are checked in
            providers.gradleProperty("platformPath").orNull?.takeIf { file(it).exists() }?.let { localPath = file(it) }
                ?: run { type = IntelliJPlatformType.PyCharmProfessional; version = providers.gradleProperty("pycharmVersion") }
            task {
                jvmArgumentProviders += CommandLineArgumentProvider {
                    listOf(
                        "-Drobot-server.port=8082",
                        "-Dide.mac.message.dialogs.as.sheets=false",
                        "-Djb.privacy.policy.text=<!--999.999-->",
                        "-Djb.consents.confirmation.enabled=false",
                        "-Didea.trust.all.projects=true",
                    )
                }
            }
            plugins { robotServerPlugin() }
        }
    }
}
