plugins {
    `java-library`
}

dependencies {
    api(project(":cctsystem-core"))
    compileOnly("net.kyori:adventure-api:4.26.1")
}
