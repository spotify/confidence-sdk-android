plugins {
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.kotlinAndroid)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.binaryCompatibilityValidation)
    id("maven-publish")
    id("signing")
}

android {
    namespace = "com.spotify.confidence.openfeature.debug"
    compileSdk = 33

    defaultConfig {
        minSdk = 21
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }

    publishing {
        singleVariant("release") {
            withJavadocJar()
            withSourcesJar()
        }
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    api(project(":Provider"))
    implementation(libs.coroutines)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinMockito)
    testImplementation(libs.kotlinxCoroutinesTest)
    testImplementation(libs.kotlinxSerialization)
    testImplementation(libs.mockWebServer)
}

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = project.extra["groupId"].toString()
            artifactId = "openfeature-provider-android-debug"
            version = project.extra["version"].toString()

            pom {
                name.set("Confidence OpenFeature Provider Debug for Android")
                description.set("Local flag inspection for the Confidence Android provider")
                url.set("https://github.com/spotify/confidence-sdk-android")
                licenses {
                    license {
                        name.set("The Apache License, Version 2.0")
                        url.set("http://www.apache.org/licenses/LICENSE-2.0.txt")
                    }
                }
                developers {
                    developer {
                        name.set("Confidence SDK maintainers")
                        organization.set("Spotify")
                    }
                }
                scm {
                    connection.set("scm:git:https://github.com/spotify/confidence-sdk-android.git")
                    url.set("https://github.com/spotify/confidence-sdk-android")
                }
            }
            afterEvaluate {
                from(components["release"])
            }
        }
    }
}

signing {
    sign(publishing.publications["release"])
}
