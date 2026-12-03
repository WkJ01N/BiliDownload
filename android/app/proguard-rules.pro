-keepattributes Signature,InnerClasses,EnclosingMethod

# Gson TypeToken & reflection safety
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken

# Compose saveable state stores these enums as Serializable Bundle values.
-keep enum io.github.bilidownload.LoginPlatform { *; }
-keep enum io.github.bilidownload.NeteaseSearchKind { *; }
-keep enum io.github.bilidownload.QueuePlatform { *; }

# Download extras and performance settings use named SharedPreferences entries.
# BiliDanmakuFormat uses stable SharedPreferences string values without reflection.
# Download telemetry is held in memory by DownloadEngine.
# Network settings use explicit SharedPreferences keys and do not use Gson reflection.
# Portable backups use an explicit versioned JSON schema and do not require model keep rules.
# Search results, audio toolbox operations, and subtitle and danmaku converters construct their models directly.

# App data models serialized by Gson (tasks.db & rememberSaveable)
# MediaItem.collectionTitle, MediaItem.sourceTags and DownloadEntry.collectionDirectory are optional for old tasks.
# DownloadEntry.outputFileNameTemplate is optional for old tasks and preserves automatic NetEase naming.
# MediaItem.externalPlatform and MediaItem.externalSourceUrl are optional for old tasks.
# PlaylistPage.collectionTitle carries the resolved collection name across pages.
-keep class io.github.bilidownload.MediaItem { *; }
-keep class io.github.bilidownload.BridgePlatform { *; }
-keep class io.github.bilidownload.Variant { *; }
-keep class io.github.bilidownload.StreamPart { *; }
-keep class io.github.bilidownload.DownloadPlan { *; }
-keep class io.github.bilidownload.DownloadEntry { *; }
-keep class io.github.bilidownload.MusicTags { *; }
-keep class io.github.bilidownload.AudioTrack { *; }
-keep class io.github.bilidownload.AudioOutput { *; }
-keep class io.github.bilidownload.XDocument { *; }
-keep class io.github.bilidownload.XContent { *; }
-keep class io.github.bilidownload.XDestination { *; }
-keep class io.github.bilidownload.BiliErrorKind { *; }
-keep class io.github.bilidownload.SessionState { *; }
-keep class io.github.bilidownload.AccountInfo { *; }
-keep class io.github.bilidownload.LoginOutcome { *; }
-keep class io.github.bilidownload.LoginResult { *; }
-keep class io.github.bilidownload.PlaylistPage { *; }
-keep class io.github.bilidownload.BiliCollectionLink { *; }
-keep class io.github.bilidownload.BiliCollectionLink$Kind { *; }
-keep class io.github.bilidownload.YoutubeCatalog { *; }
-keep class io.github.bilidownload.NeteaseSong { *; }
-keep class io.github.bilidownload.NeteaseLink { *; }
-keep class io.github.bilidownload.NeteaseKind { *; }
-keep class io.github.bilidownload.NeteaseCatalog { *; }

# Keep TagLib JNI bindings
-keep class com.kyant.taglib.** { *; }
