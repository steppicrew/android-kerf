# Kerf's own code needs no keep rules: no reflection, no serialization by class name (projects are
# written with org.json by hand). Libraries (Media3, Play Billing, DataStore, Compose) ship theirs.

# Readable crash reports in Play: keep file names and line numbers (the mapping file maps the rest).
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
