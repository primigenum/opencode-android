// Plugins come from build-logic (convention plugins: opencode.android.library,
// opencode.android.feature, opencode.android.application).

val robolectricSdkDir = layout.buildDirectory.dir("robolectric-sdks")
val robolectricSdk34Dir = layout.buildDirectory.dir("robolectric-sdks-api34")
// Resolve each SDK separately: Gradle would select just one version in a shared configuration.
val prepareRobolectricSdk35 = tasks.register<Copy>("prepareRobolectricSdk35") {
    from(configurations.detachedConfiguration(libs.android.all.api35.get()).apply { isTransitive = false })
    into(robolectricSdkDir)
}
// Only :feature:system pins @Config(sdk = [34]) (ShareHandoffTests), and its test JVM needs both
// jars in one directory.
val prepareRobolectricSdk34 = tasks.register<Copy>("prepareRobolectricSdk34") {
    from(configurations.detachedConfiguration(libs.android.all.api35.get()).apply { isTransitive = false })
    from(configurations.detachedConfiguration(libs.android.all.api34.get()).apply { isTransitive = false })
    into(robolectricSdk34Dir)
}

subprojects {
    val robolectricJars = if (path == ":feature:system") prepareRobolectricSdk34 else prepareRobolectricSdk35
    val robolectricSdkRoot = if (path == ":feature:system") robolectricSdk34Dir else robolectricSdkDir
    tasks.withType<Test>().configureEach {
        // Local runs enforce wall-clock budgets; don't reuse CI results for those runs.
        inputs.property("ci", providers.environmentVariable("CI").orElse("false"))
        if (configurations.getByName("testImplementation").dependencies.any { it.group == "org.robolectric" && it.name == "robolectric" }) {
            inputs.files(robolectricJars).withPathSensitivity(PathSensitivity.RELATIVE)
            systemProperty("robolectric.offline", "true")
            systemProperty("robolectric.dependency.dir", robolectricSdkRoot.get().asFile.relativeTo(workingDir).path)
        }
    }
}
