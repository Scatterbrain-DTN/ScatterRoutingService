import java.io.File
includeBuild("meshtastic-sdk/")
include(":scatterbrainSDK")
include(":app")
project(":scatterbrainSDK").projectDir = File("scatterbrainSDK/scatterbrainSDK")
include(":annotation")
project(":annotation").projectDir = File("annotation")
include(":ser")
project(":ser").projectDir = File("ser")

