import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    // OpenCV 자바 API (org.opencv.*). 안드로이드 앱은 org.opencv:opencv 4.9.0, PC판은 openpnp 4.9.0 이 실제 라이브러리를 넣는다
    compileOnly("org.openpnp:opencv:4.9.0-0")
    testImplementation("org.openpnp:opencv:4.9.0-0")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    // 테스트는 PC판이 받아 둔 지도·스크린샷을 쓴다
    systemProperty("st.pcdata", rootProject.projectDir.parentFile.absolutePath)
    maxHeapSize = "3g"
}
