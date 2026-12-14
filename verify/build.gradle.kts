plugins {
    kotlin("jvm") version "2.1.20"
}

kotlin { jvmToolchain(21) }

sourceSets {
    main {
        kotlin.srcDirs("../app/src/main/java", "stub")
    }
    test {
        kotlin.srcDirs("../app/src/test/java")
    }
}

dependencies {
    compileOnly("org.robolectric:android-all:15-robolectric-12650502")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    testImplementation("junit:junit:4.13.2")
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions.allWarningsAsErrors.set(false)
}
