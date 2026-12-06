plugins { kotlin("jvm"); application }
application { mainClass.set("dev.surgebridge.core.InspectProfileKt") }
tasks.named<JavaExec>("run") { workingDir = rootProject.projectDir }
kotlin { jvmToolchain(17) }
dependencies {
    implementation("com.google.code.gson:gson:2.11.0")
    testImplementation("junit:junit:4.13.2")
}
tasks.test { testLogging { events("passed", "skipped", "failed") } }
