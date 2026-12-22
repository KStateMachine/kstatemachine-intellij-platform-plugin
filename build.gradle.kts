import org.jetbrains.changelog.Changelog
import org.jetbrains.changelog.markdownToHTML
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("java") // Java support
    alias(libs.plugins.kotlin) // Kotlin support
    alias(libs.plugins.intelliJPlatform) // IntelliJ Platform Gradle Plugin
    alias(libs.plugins.changelog) // Gradle Changelog Plugin
    alias(libs.plugins.qodana) // Gradle Qodana Plugin
    alias(libs.plugins.kover) // Gradle Kover Plugin
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

// Set the JVM language level used to build the project.
kotlin {
    jvmToolchain(21)
    compilerOptions {
        optIn.add("ru.nsk.kstatemachine.trace.format.ExperimentalTraceFormatApi")
        // The plugin runs on the IDE's bundled Kotlin stdlib (kotlin.stdlib.default.dependency=false),
        // which is older than our compiler. Kotlin 2.5 otherwise emits calls to stdlib classes such as
        // kotlin.internal.ThrowNoWhenBranchMatchedExceptionKt that 2026.2/2026.3 lack, failing at runtime
        // (verifyPlugin reports them as unresolved). Raise these with the minimum supported IDE's stdlib.
        apiVersion.set(KotlinVersion.KOTLIN_2_4)
        languageVersion.set(KotlinVersion.KOTLIN_2_4)
    }
}

// Configure project's dependencies
repositories {
    mavenCentral()
    // Unreleased KStateMachine artifacts published from the library repo with `publishToMavenLocal`, until the
    // trace format is released. Only the library group is resolved from here. CI does not have them yet.
    mavenLocal {
        content { includeGroup("io.github.nsk90") }
    }

    // IntelliJ Platform Gradle Plugin Repositories Extension - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-repositories-extension.html
    intellijPlatform {
        defaultRepositories()
    }
}

// Dependencies are managed with Gradle version catalog - read more: https://docs.gradle.org/current/userguide/platforms.html#sub:version-catalog
dependencies {
    // Live inspector. The plugin depends only on the trace format, never on the library itself.
    // kotlinx-serialization and slf4j are bundled by the IntelliJ Platform: use the platform's copies.
    // The trace format declares the oldest serialization version the supported platforms bundle.
    implementation(libs.kstatemachine.trace.format) {
        exclude(group = "org.jetbrains.kotlinx")
    }
    implementation(libs.java.websocket) {
        exclude(group = "org.slf4j")
    }

    // Kotest assertions inside otherwise-JUnit3 BasePlatformTestCase tests —
    // gives us `actual shouldBe expected` instead of the bare `assertEquals`,
    // with cleaner multi-line string diffs in the IDE runner.
    //
    // Kotest 6 transitively pulls in upstream `kotlinx-coroutines-core`, which
    // shadows JetBrains' patched build that the platform test framework needs
    // (`runBlockingWithParallelismCompensation` is a JB-internal extension
    // missing from upstream — its absence surfaces as a NoSuchMethodError at
    // test bootstrap). Excluding the transitive coroutines lets the
    // platform-bundled JB build win the classpath race.
    testImplementation(libs.kotest.assertions.core) {
        exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core")
        exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core-jvm")
    }
    // BasePlatformTestCase extends junit.framework.TestCase (the JUnit3 API).
    // The IntelliJ platform test framework ships an internal copy at runtime
    // but doesn't expose it on the test compile classpath — we add JUnit 4
    // which bundles the `junit.framework` compat package needed at compile.
    testImplementation(libs.junit)

    // IntelliJ Platform Gradle Plugin Dependencies Extension - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html
    intellijPlatform {
        create(providers.gradleProperty("platformType"), providers.gradleProperty("platformVersion"))

        // Plugin Dependencies. Uses `platformBundledPlugins` property from the gradle.properties file for bundled IntelliJ Platform plugins.
        bundledPlugins(providers.gradleProperty("platformBundledPlugins").map { it.split(',') })

        // Plugin Dependencies. Uses `platformPlugins` property from the gradle.properties file for plugin from JetBrains Marketplace.
        plugins(providers.gradleProperty("platformPlugins").map { it.split(',') })

        pluginVerifier()
        zipSigner()
        testFramework(TestFrameworkType.Platform)
    }
}

// Configure IntelliJ Platform Gradle Plugin - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-extension.html
intellijPlatform {
    // Skip the sandbox roundtrip that would otherwise launch a full IDE to harvest searchable options.
    // The only settings page (Tools | KStateMachine Live Inspector) is still found by its title.
    buildSearchableOptions = false

    pluginConfiguration {
        version = providers.gradleProperty("pluginVersion")

        // Extract the <!-- Plugin description --> section from README.md and provide for the plugin's manifest
        description = providers.fileContents(layout.projectDirectory.file("README.md")).asText.map {
            val start = "<!-- Plugin description -->"
            val end = "<!-- Plugin description end -->"

            with(it.lines()) {
                if (!containsAll(listOf(start, end))) {
                    throw GradleException("Plugin description section not found in README.md:\n$start ... $end")
                }
                subList(indexOf(start) + 1, indexOf(end)).joinToString("\n").let(::markdownToHTML)
            }
        }

        val changelog = project.changelog // local variable for configuration cache compatibility
        // Get the latest available change notes from the changelog file
        changeNotes = providers.gradleProperty("pluginVersion").map { pluginVersion ->
            with(changelog) {
                renderItem(
                    (getOrNull(pluginVersion) ?: getUnreleased())
                        .withHeader(false)
                        .withEmptySections(false),
                    Changelog.OutputType.HTML,
                )
            }
        }

        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = providers.gradleProperty("pluginUntilBuild")
        }
    }

    signing {
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
        // CI passes the key material in as secrets; locally it is read from the
        // git-ignored files next to this build script (which CI does not have).
        privateKey = providers.environmentVariable("PRIVATE_KEY")
            .orElse(providers.fileContents(layout.projectDirectory.file("private-kstatemachine.pem")).asText)
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
            .orElse(providers.fileContents(layout.projectDirectory.file("chain.crt")).asText)
    }

    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
        // The pluginVersion is based on the SemVer (https://semver.org) and supports pre-release labels, like 2.1.7-alpha.3
        // Specify pre-release label to publish the plugin in a custom Release Channel automatically. Read more:
        // https://plugins.jetbrains.com/docs/intellij/deployment.html#specifying-a-release-channel
        channels = providers.gradleProperty("pluginVersion").map { listOf(it.substringAfter('-', "").substringBefore('.').ifEmpty { "default" }) }
    }

    pluginVerification {
        ides {
            recommended()
        }
    }
}

// Configure Gradle Changelog Plugin - read more: https://github.com/JetBrains/gradle-changelog-plugin
changelog {
    groups.empty()
    repositoryUrl = providers.gradleProperty("pluginRepositoryUrl")
}

// Configure Gradle Kover Plugin - read more: https://github.com/Kotlin/kotlinx-kover#configuration
kover {
    reports {
        total {
            xml {
                onCheck = true
            }
        }
    }
}

tasks {
    wrapper {
        gradleVersion = providers.gradleProperty("gradleVersion").get()
    }

    publishPlugin {
        dependsOn(patchChangelog)
    }
}

intellijPlatformTesting {
    runIde {
        register("runIdeForUiTests") {
            task {
                jvmArgumentProviders += CommandLineArgumentProvider {
                    listOf(
                        "-Drobot-server.port=8082",
                        "-Dide.mac.message.dialogs.as.sheets=false",
                        "-Djb.privacy.policy.text=<!--999.999-->",
                        "-Djb.consents.confirmation.enabled=false",
                    )
                }
            }

            plugins {
                robotServerPlugin()
            }
        }
    }
}
