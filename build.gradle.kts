plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.baselineprofile) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.roborazzi) apply false
    alias(libs.plugins.detekt)
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.kover)
}

subprojects {
    apply(plugin = "org.jlleitschuh.gradle.ktlint")
    apply(plugin = "io.gitlab.arturbosch.detekt")
    // Coverage for the app and core only: the benchmarks are not tested code, and their variants would build the app
    // with R8 in each CI run.
    if (name != "baselineprofile") apply(plugin = "org.jetbrains.kotlinx.kover")

    // A failed test's message and cause in the log, not only its class and line: CI's log is often all there is.
    tasks.withType<Test>().configureEach {
        testLogging {
            events("failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }

    extensions.configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension> {
        buildUponDefaultConfig = true
        config.setFrom(rootProject.file("config/detekt.yml"))
        // Besides the default main and test sources: core's test fixtures, and the app's test code shared with the
        // emulator tests.
        source.from("src/testFixtures/kotlin", "src/sharedTest/java")
        parallel = true
    }
}

dependencies {
    kover(project(":core"))
    kover(project(":app"))
}
