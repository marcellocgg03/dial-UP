// AGP 9 has built-in Kotlin and defaults to an older KGP. Raising it is done once, here, via
// the buildscript classpath (documented mechanism). The Kotlin plugins themselves are applied
// without a version in the modules (Pitfall 14).
buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    }
}

plugins {
    id("com.android.application") version "9.4.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    // detekt 2.0 is a pre-release, pinned on purpose: it is the line built for this Kotlin and AGP.
    id("dev.detekt") version "2.0.0-alpha.7" apply false
    id("org.jlleitschuh.gradle.ktlint") version "14.2.0" apply false
}

// The baselines hold old findings. A change that moves code under one fixes the finding
// or regenerates that module's baselines (:<module>:detektBaseline :<module>:ktlintGenerateBaseline).
subprojects {
    apply(plugin = "dev.detekt")
    apply(plugin = "org.jlleitschuh.gradle.ktlint")

    extensions.configure<dev.detekt.gradle.extensions.DetektExtension> {
        buildUponDefaultConfig = true
        config.setFrom(rootProject.file("config/detekt/detekt.yml"))
        baseline = file("detekt-baseline.xml")
        source.setFrom(
            listOf(
                "src/main/kotlin",
                "src/test/kotlin",
                "src/debug/kotlin",
                "src/release/kotlin",
                "src/testDebug/kotlin",
                "src/testFixtures/kotlin",
            ).filter { file(it).isDirectory },
        )
    }
    extensions.configure<org.jlleitschuh.gradle.ktlint.KtlintExtension> {
        version.set("1.8.0")
        baseline.set(file("ktlint-baseline.xml"))
    }
}
