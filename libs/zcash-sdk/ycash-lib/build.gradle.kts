// The native library for Ycash. Run generate.py before building.

plugins {
    id("org.mozilla.rust-android-gradle.rust-android")
    id("com.android.library")
    id("zcash-sdk.android-conventions")
    id("maven-publish")
    id("signing")
    id("zcash-sdk.publishing-conventions")
}

mavenPublishing {
    coordinates(
        artifactId = "ycash-android-backend"
    )
}

android {
    namespace = "cash.z.ecc.android.ycash"

    buildTypes {
        create("benchmark") {
            initWith(buildTypes.getByName("release"))
            matchingFallbacks += listOf("release")
        }
    }
}

// The same settings as in backend-lib
cargo {
    module = "."
    libname = "ycashwalletsdk"
    targets = listOf("arm64", "x86_64")
    val minSdkVersion = project.property("ANDROID_MIN_SDK_VERSION").toString().toInt()
    apiLevels = targets!!.associateWith { minSdkVersion }
    profile = "release"
    extraCargoBuildArguments = listOf("--locked")
    prebuiltToolchains = true
    // https://developer.android.com/about/versions/15/behavior-changes-all#16-kb
    exec = { spec, _ ->
        spec.environment["RUST_ANDROID_GRADLE_CC_LINK_ARG"] = "-Wl,-z,max-page-size=16384"
    }
}

project.afterEvaluate {
    tasks
        .matching {
            name.contains("^merge.+JniLibFolders$".toRegex())
        }
        .configureEach {
            dependsOn("cargoBuild")
            inputs.dir(layout.buildDirectory.dir("rustJniLibs/android").get().asFile)
        }
}
