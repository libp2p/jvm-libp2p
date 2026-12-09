plugins {
    id("com.google.protobuf").version("0.9.4")
    id("me.champeau.jmh").version("0.7.3")
}

// https://docs.gradle.org/current/userguide/java_testing.html#ex-disable-publishing-of-test-fixtures-variants
val javaComponent = components["java"] as AdhocComponentWithVariants
javaComponent.withVariantsFromConfiguration(configurations["testFixturesApiElements"]) { skip() }
javaComponent.withVariantsFromConfiguration(configurations["testFixturesRuntimeElements"]) { skip() }

dependencies {
    api("io.netty:netty-common")
    api("io.netty:netty-buffer")
    api("io.netty:netty-transport")
    implementation("io.netty:netty-handler")
    implementation("io.netty:netty-codec-http")
    implementation("io.netty:netty-codec-protobuf")
    implementation("io.netty:netty-transport-classes-epoll")
    implementation("io.netty:netty-codec-native-quic")
    // OS-specific bindings
    implementation("io.netty:netty-codec-native-quic::linux-x86_64")
    implementation("io.netty:netty-codec-native-quic::linux-aarch_64")
    implementation("io.netty:netty-codec-native-quic::osx-x86_64")
    implementation("io.netty:netty-codec-native-quic::osx-aarch_64")
    implementation("io.netty:netty-codec-native-quic::windows-x86_64")
    implementation("io.netty:netty-tcnative-boringssl-static::linux-x86_64")
    implementation("io.netty:netty-tcnative-boringssl-static::linux-aarch_64")
    implementation("io.netty:netty-tcnative-boringssl-static::osx-x86_64")
    implementation("io.netty:netty-tcnative-boringssl-static::osx-aarch_64")
    implementation("io.netty:netty-tcnative-boringssl-static::windows-x86_64")

    api("com.google.protobuf:protobuf-java")

    implementation("com.github.multiformats:java-multibase")
    implementation("tech.pegasys:noise-java")

    implementation("org.bouncycastle:bcprov-jdk18on")
    implementation("org.bouncycastle:bcpkix-jdk18on")

    testImplementation(project(":tools:schedulers"))

    testFixturesApi("org.apache.logging.log4j:log4j-core")
    testFixturesImplementation(project(":tools:schedulers"))
    testFixturesImplementation("io.netty:netty-transport-classes-epoll")
    testFixturesImplementation("io.netty:netty-handler")
    testFixturesImplementation("org.junit.jupiter:junit-jupiter-api")

    jmhImplementation(project(":tools:schedulers"))
}

// WaggleRustInteropTest runs only when WAGGLE_RUST_PEER names the Rust test peer's binary. Declare
// both as inputs, so that setting the variable or rebuilding the binary reruns the tests instead of
// replaying an earlier result in which they were skipped.
tasks.test {
    val waggleRustPeer = System.getenv("WAGGLE_RUST_PEER").orEmpty()
    inputs.property("waggleRustPeer", waggleRustPeer)
    if (waggleRustPeer.isNotEmpty()) inputs.files(waggleRustPeer).withPropertyName("waggleRustPeerBinary")
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc"
    }

    tasks["clean"].doFirst { delete(generatedFilesBaseDir) }

    idea {
        module {
            sourceDirs.add(file("$generatedFilesBaseDir/main/java"))
        }
    }
}
