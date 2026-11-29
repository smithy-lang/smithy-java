plugins {
    id("smithy-java.module-conventions")
}

description = "Persistent-registration epoll sockets for virtual threads, shared by the HTTP client and server"

extra["displayName"] = "Smithy :: Java :: HTTP :: Epoll"
extra["moduleName"] = "software.amazon.smithy.java.http.epoll"

dependencies {
    implementation(project(":logging"))
    implementation(libs.smithy.utils)

    // netty-common provides the Timer the read-deadline watchdog uses.
    api("io.netty:netty-common:4.2.21.Final")

    // io.netty.channel.unix.Socket and io.netty.channel.epoll.{Native,EpollEventArray,Epoll}. The classes are
    // cross-platform; the native library is pulled per architecture at runtime only and gated behind
    // Epoll.isAvailable(), so hosts other than Linux never load it.
    api("io.netty:netty-transport-native-epoll:4.2.21.Final")
    runtimeOnly("io.netty:netty-transport-native-epoll:4.2.21.Final:linux-x86_64")
    runtimeOnly("io.netty:netty-transport-native-epoll:4.2.21.Final:linux-aarch_64")
}
