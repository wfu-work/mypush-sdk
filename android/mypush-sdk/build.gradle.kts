plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.serialization")
    `maven-publish`
}

val sdkVersion = (findProperty("mypushVersion") as String?)
    ?.takeIf { it.isNotBlank() }
    ?: System.getenv("MYPUSH_SDK_VERSION")?.takeIf { it.isNotBlank() }
    ?: "0.1.0"

group = "com.xiaoxi.mypush"
version = sdkVersion

android {
    namespace = "com.xiaoxi.mypush.sdk"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
        buildConfigField("String", "SDK_VERSION", "\"$sdkVersion\"")
    }

    lint {
        targetSdk = 35
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.5.0")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.work:work-runtime-ktx:2.10.0") {
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk7")
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk8")
    }
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:5.5.1")
}

val staticRepoDir = (findProperty("staticRepoDir") as String?)
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?: layout.buildDirectory.dir("maven-repo").get().asFile

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                groupId = "com.xiaoxi.mypush"
                artifactId = "mypush-sdk"
                version = sdkVersion
                from(components["release"])

                pom {
                    name.set("MyPush Android SDK")
                    description.set("Zero-GMS Android push notification SDK for MyPush self-hosted push center.")
                    url.set("https://github.com/wfu-work/mypush-sdk")
                    licenses {
                        license {
                            name.set("The MIT License")
                            url.set("https://opensource.org/licenses/MIT")
                        }
                    }
                    developers {
                        developer {
                            id.set("wfu-work")
                            name.set("MyPush Maintainers")
                            url.set("https://github.com/wfu-work")
                        }
                    }
                    scm {
                        url.set("https://github.com/wfu-work/mypush-sdk")
                        connection.set("scm:git:git://github.com/wfu-work/mypush-sdk.git")
                        developerConnection.set("scm:git:ssh://git@github.com:wfu-work/mypush-sdk.git")
                    }
                }
            }
        }
        repositories {
            maven {
                name = "GitHubPackages"
                url = uri("https://maven.pkg.github.com/wfu-work/mypush-sdk")
                credentials {
                    username = (findProperty("gpr.user") as String?) ?: System.getenv("GITHUB_ACTOR") ?: ""
                    password = (findProperty("gpr.key") as String?) ?: System.getenv("GITHUB_TOKEN") ?: ""
                }
            }
            maven {
                name = "StaticRepo"
                url = uri(staticRepoDir)
            }
        }
    }
}
