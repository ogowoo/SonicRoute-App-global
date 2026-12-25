plugins {
    id("com.android.application") version "8.10.1" apply false
    id("com.android.library") version "8.10.1" apply false
    kotlin("android") version "2.2.20" apply false
    kotlin("jvm") version "2.2.20" apply false
}

val androidCompileSdk by extra(35)
val androidMinSdk by extra(29)
val androidBuildTools by extra("35.0.0")
