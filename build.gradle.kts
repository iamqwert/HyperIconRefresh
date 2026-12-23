buildscript {
    configurations.classpath {
        resolutionStrategy {
            force("org.bitbucket.b_c:jose4j:0.9.7")
            force("org.jdom:jdom2:2.0.6.1")
            force("org.apache.commons:commons-lang3:3.18.0")
        }
    }
}

plugins {
    id("com.android.application") version "9.6.0-rc01" apply false
}

allprojects {
    configurations.matching { it.name == "androidLintTool" }.configureEach {
        resolutionStrategy {
            force("org.apache.commons:commons-lang3:3.18.0")
        }
    }
}
