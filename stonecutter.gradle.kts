plugins {
    id("net.neoforged.moddev") version "2.0.152" apply false
    id("dev.kikugie.stonecutter")
    id("project.base")
}

stonecutter active rootProject.file("active.txt")

stonecutter parameters {
    val (version, loader) = current.project.split("-", limit = 2)
    properties.tags(version, loader)

    constants.match(
        loader, "fabric", "neoforge", "forge"
    )
}

stonecutter handlers {
    inherit("cfg", "toml")
}

stonecutter tasks {
    order("publishModrinth")
    order("publishCurseforge")
}

allprojects {
    version = rootProject.version
}
