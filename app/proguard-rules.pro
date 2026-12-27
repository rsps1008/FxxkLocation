# Preserve source and line information for retracing optimized Release crashes.
-keepattributes SourceFile,LineNumberTable

# AndroidX Lifecycle consumer rules retain the Application constructors used by
# viewModel() for MainViewModel and SettingsViewModel and allow class renaming.
# Manifest components are covered by AGP's generated rules. App resources use
# compiled references, and Nominatim JSON is parsed with explicit field keys.
