pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "ClearVoice Recorder"
include(":app")
include(":ratingkit")
project(":ratingkit").projectDir = file("/Users/sushanthtiruvaipati/Documents/GitHub/RatingKit-Android/ratingkit")
include(":whatsnew")
project(":whatsnew").projectDir = file("/Users/sushanthtiruvaipati/Documents/GitHub/RatingKit-Android/whatsnew")
include(":update")
project(":update").projectDir = file("/Users/sushanthtiruvaipati/Documents/GitHub/RatingKit-Android/update")
include(":enjoy")
project(":enjoy").projectDir = file("/Users/sushanthtiruvaipati/Documents/GitHub/RatingKit-Android/enjoy")
include(":notices")
project(":notices").projectDir = file("/Users/sushanthtiruvaipati/Documents/GitHub/RatingKit-Android/notices")
// UserSignalKit: id-free Enjoy counters (feedback/RatingCounters.kt), same include as the sibling apps
include(":usersignal")
project(":usersignal").projectDir = file("/Users/sushanthtiruvaipati/Documents/GitHub/UserSignalKit-Android/usersignal")

include(":crosspromokit")
project(":crosspromokit").projectDir = file("/Users/sushanthtiruvaipati/Documents/GitHub/CrossPromoKit-Android/crosspromokit")

// Test-only: screen geometry check (system bars, gesture insets, dark, German, 1.3x font). testImplementation only.
include(":screengeometry")
project(":screengeometry").projectDir = file("/Users/sushanthtiruvaipati/Documents/GitHub/RatingKit-Android/screengeometry")

// RatingKit-Android bad-state kit (2026-12-31, release-process item 7): lint rules for taps that can silently do nothing,
// and test helpers that drive a screen through offline / permission refused / no app / empty vs error / expired session / cancelled.
include(":lint-checks")
project(":lint-checks").projectDir = file("/Users/sushanthtiruvaipati/Documents/GitHub/RatingKit-Android/lint-checks")
include(":badstate-testing")
project(":badstate-testing").projectDir = file("/Users/sushanthtiruvaipati/Documents/GitHub/RatingKit-Android/badstate-testing")
