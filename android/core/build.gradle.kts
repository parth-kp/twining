plugins { id("org.jetbrains.kotlin.jvm") }

kotlin { jvmToolchain(17) }

dependencies {
    compileOnly("org.json:json:20250517")
    testImplementation("org.json:json:20250517")
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    systemProperty("twining.peer", providers.gradleProperty("twiningPeer").getOrElse(""))
    // A second computer for the tests with two. May be the other platform's, or an older version.
    systemProperty("twining.peer2", providers.gradleProperty("twiningPeer2").getOrElse(""))
    testLogging { events("passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
