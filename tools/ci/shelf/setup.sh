# Sourced only inside disposable trees by run.sh and cross.sh.
if [[ -n "${BENCH_REF:-}" ]]; then
    sed -i '/override fun onCreate() {/a\        val perfStart = System.nanoTime()' app/src/main/java/$pkg/App.kt
    sed -i '/FontManager.init(this)/a\        System.setProperty("appNanos", (System.nanoTime() - perfStart).toString())' app/src/main/java/$pkg/App.kt
fi
cat > "app/src/main/java/$pkg/sync/AccountVault.kt" <<KOTLIN
package com.ggumtak.readeraplus.sync
import android.content.Context
internal object AccountVault {
    fun read(c: Context): SyncAccount? = SyncAccount(System.getProperty("testShelf"), "test", "secret", "A", true)
    fun clear(c: Context) {}
    fun save(c: Context, a: SyncAccount) {}
}
KOTLIN
cat >> app/build.gradle.kts <<'KOTLIN'

android.testOptions.unitTests.isIncludeAndroidResources = true
dependencies { testImplementation("org.robolectric:robolectric:4.14.1") }
tasks.withType<Test>().configureEach {
    maxHeapSize = "3g"
    forkEvery = 1
    systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
    systemProperty("shots", rootProject.projectDir.absolutePath)
    systemProperty("testShelf", "http://127.0.0.1:" + rootProject.file("port").readText())
}
KOTLIN
cat >> app/build.gradle.kts <<'KOTLIN'
// Resolve the exact debug test classpath for independent JUnitCore forks.
tasks.register("writeShelfClasspath") {
    val debugSuite = project.tasks.named<Test>("testDebugUnitTest").get()
    dependsOn(debugSuite.taskDependencies.getDependencies(debugSuite))
    doLast { rootProject.file("cp").writeText(debugSuite.classpath.asPath) }
}
KOTLIN
