// SPDX-License-Identifier: Apache-2.0
plugins {
    id("ostrom.kmp")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(projects.platform)
            api(projects.mcp)
            implementation(libs.serialization.json)
        }
    }
}
