plugins {
    id("opencode.android.feature")
}

android {
    namespace = "ai.opencode.feature.voice"
    // FloatingCallStageTests and VoiceCallReplayViewTests mount ComposeView.
    testOptions.unitTests.isIncludeAndroidResources = true
}

// The graph is acyclic: media, voice, system < transcript, composer, settings < session < drawer <
// app.
dependencies {
    implementation(libs.webrtc)
    implementation(libs.androidx.lifecycle.process)
    // Audio in Calls: plays an agent's track on the call's route.
    implementation(libs.media3.exoplayer)
    // System back (and predictive back) steps the floating call's card and sheet down.
    implementation(libs.androidx.activity.compose)
    // The real VoiceHapticEngine (Vibrator, ProcessLifecycleOwner) in the ported teardown test.
    testImplementation(libs.robolectric)
}
