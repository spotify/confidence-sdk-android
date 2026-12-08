-keepclassmembers class com.spotify.confidence.openfeature.ConfidenceFeatureProvider {
    private com.spotify.confidence.Confidence confidenceForDebug();
}
-keepclassmembers class com.spotify.confidence.Confidence {
    private kotlin.Pair readFlagResolutionsForDebug();
}
