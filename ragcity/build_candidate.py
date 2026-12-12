"""Package the compiled server core and adapter into the verified Fabric artifact."""

import argparse
import copy
import hashlib
import io
import json
from pathlib import Path
import zipfile

ROOT = Path(__file__).resolve().parent
ORIGINAL_SHA512 = (
    "e865dc2bdc0f18b1b76df33b50e17882fe865b55d2a1c15d7c54a6347a9443498"
    "f06f55396ac21a515fdf312be646c48e7f2daaf3178590ad5b410648514776e"
)
CORE_ENTRY = "META-INF/jars/core-0.1.0.jar"
ADAPTER_ENTRY = "dev/alinco8/xmmp/server/ServerHostImpl.class"
SERVER_STARTUP = "dev/alinco8/xmmp/server/XMMPServer"
IMPORT_ADAPTER = "dev/alinco8/xmmp/server/UnifiedSurfaceReader"
TILE_CODEC = "dev/alinco8/xmmp/io/TilePayloadCodec"
FIX_REVISION = 9
CANDIDATE_VERSION = f"1.3.0+26.2-fabric.ragcity-serverfix.{FIX_REVISION}"
OUTPUT_NAME = f"xmmp-1.3.0+26.2-fabric-ragcity-serverfix.{FIX_REVISION}.jar"


def build(original: Path, output: Path) -> None:
    original_bytes = original.read_bytes()
    if hashlib.sha512(original_bytes).hexdigest() != ORIGINAL_SHA512:
        raise ValueError("The input is not the verified official XMMP 1.3.0 Fabric JAR")

    compiled = ROOT.parent / "core/build/libs/core-0.1.0.jar"
    with zipfile.ZipFile(ROOT / "adapter/build/libs/adapter.jar") as adapter:
        replacements = {ADAPTER_ENTRY: adapter.read(ADAPTER_ENTRY)}
        codec_classes = {
            entry: adapter.read(entry) for entry in adapter.namelist()
            if entry.endswith(".class") and (entry == f"{TILE_CODEC}.class" or entry.startswith(TILE_CODEC + "$"))
        }
        if f"{TILE_CODEC}.class" not in codec_classes:
            raise ValueError("Missing compiled tile payload codec")
        replacements.update(codec_classes)
        startup_classes = {
            entry: adapter.read(entry) for entry in adapter.namelist()
            if entry.endswith(".class") and (entry == f"{SERVER_STARTUP}.class" or entry.startswith(SERVER_STARTUP + "$"))
        }
        if f"{SERVER_STARTUP}.class" not in startup_classes:
            raise ValueError("Missing compiled server startup")
        replacements.update(startup_classes)
        import_classes = {
            entry: adapter.read(entry) for entry in adapter.namelist()
            if entry.endswith(".class") and (entry == f"{IMPORT_ADAPTER}.class" or entry.startswith(IMPORT_ADAPTER + "$"))
        }
        if f"{IMPORT_ADAPTER}.class" not in import_classes:
            raise ValueError("Missing compiled Unified import adapter")

    with zipfile.ZipFile(io.BytesIO(original_bytes)) as outer:
        original_codec_classes = {
            entry for entry in outer.namelist()
            if entry.endswith(".class") and (entry == f"{TILE_CODEC}.class" or entry.startswith(TILE_CODEC + "$"))
        }
        if codec_classes.keys() != original_codec_classes:
            raise ValueError("Tile payload codec classes differ from the official artifact")
        original_startup_classes = {
            entry for entry in outer.namelist()
            if entry.endswith(".class") and (entry == f"{SERVER_STARTUP}.class" or entry.startswith(SERVER_STARTUP + "$"))
        }
        if startup_classes.keys() != original_startup_classes:
            raise ValueError("Server startup classes differ from the official artifact")
        if import_classes.keys() & set(outer.namelist()):
            raise ValueError("Import classes collide with upstream entries")
        with zipfile.ZipFile(io.BytesIO(outer.read(CORE_ENTRY))) as old_core:
            with zipfile.ZipFile(compiled) as new_core:
                allowed = (
                    "dev/alinco8/xmmp/core/TickDispatcher",
                    "dev/alinco8/xmmp/core/server/ServerSession",
                    "dev/alinco8/xmmp/core/server/PlayerState",
                    "dev/alinco8/xmmp/core/server/ServerDownloadBudget",
                    "dev/alinco8/xmmp/core/server/SyncTelemetry",
                    "dev/alinco8/xmmp/core/server/Outbound",
                    "dev/alinco8/xmmp/core/server/RegionPriority",
                    "dev/alinco8/xmmp/core/server/UnifiedSurfaceImport",
                    "dev/alinco8/xmmp/core/server/io/RegionFile",
                    "dev/alinco8/xmmp/core/server/io/ServerRegionFileKt",
                    "dev/alinco8/xmmp/core/server/io/ServerRegionStore",
                    "dev/alinco8/xmmp/core/server/io/RegionPayloadCache",
                    "dev/alinco8/xmmp/core/common/ServerHost",
                    "dev/alinco8/xmmp/core/config/ConfigIO",
                    "dev/alinco8/xmmp/core/config/ServerConfig",
                    "dev/alinco8/xmmp/core/io/FileChannelPool",
                )
                old_classes = {n: old_core.read(n) for n in old_core.namelist() if n.endswith(".class")}
                new_classes = {n: new_core.read(n) for n in new_core.namelist() if n.endswith(".class")}
                changed = {
                    n for n in old_classes.keys() | new_classes.keys()
                    if old_classes.get(n) != new_classes.get(n)
                }
                if not changed or any(not n.startswith(allowed) for n in changed):
                    raise ValueError(f"Unexpected core class changes: {sorted(changed)}")

                core_metadata = json.loads(old_core.read("fabric.mod.json"))
                core_metadata["version"] = f"0.1.1-ragcity.{FIX_REVISION}"
                core_metadata["environment"] = "server"
                nested_bytes = io.BytesIO()
                with zipfile.ZipFile(nested_bytes, "w", zipfile.ZIP_DEFLATED) as nested:
                    for entry in new_core.infolist():
                        if entry.filename != "fabric.mod.json":
                            nested.writestr(copy.copy(entry), new_core.read(entry.filename))
                    nested.writestr("fabric.mod.json", json.dumps(core_metadata, indent=2))
                    for entry in old_core.infolist():
                        if entry.filename not in new_core.namelist() and entry.filename != "fabric.mod.json" and not entry.filename.endswith((".class", ".kotlin_module", "/")):
                            nested.writestr(copy.copy(entry), old_core.read(entry.filename))

        metadata = json.loads(outer.read("fabric.mod.json"))
        metadata["version"] = CANDIDATE_VERSION
        metadata["environment"] = "server"
        metadata["name"] += f" (RagCity Server Fix {FIX_REVISION})"
        output.parent.mkdir(parents=True, exist_ok=True)
        temporary = output.with_suffix(".jar.building")
        with zipfile.ZipFile(temporary, "w") as candidate:
            for entry in outer.infolist():
                data = outer.read(entry.filename)
                if entry.filename == CORE_ENTRY:
                    data = nested_bytes.getvalue()
                elif entry.filename in replacements:
                    data = replacements[entry.filename]
                elif entry.filename == "fabric.mod.json":
                    data = json.dumps(metadata, indent=2).encode()
                candidate.writestr(copy.copy(entry), data)
            for name in sorted(import_classes):
                candidate.writestr(name, import_classes[name], compress_type=zipfile.ZIP_DEFLATED)

        with zipfile.ZipFile(temporary) as candidate:
            if candidate.testzip() is not None:
                raise ValueError("Candidate ZIP CRC validation failed")
            if candidate.namelist() != outer.namelist() + sorted(import_classes):
                raise ValueError("Outer artifact entry list changed")
            for name in outer.namelist():
                if name not in replacements and name not in (CORE_ENTRY, "fabric.mod.json") and candidate.read(name) != outer.read(name):
                    raise ValueError(f"Unexpected outer artifact change: {name}")
            with zipfile.ZipFile(io.BytesIO(candidate.read(CORE_ENTRY))) as nested:
                if nested.testzip() is not None:
                    raise ValueError("Nested core ZIP CRC validation failed")
        temporary.replace(output)

    checksum = hashlib.sha256(output.read_bytes()).hexdigest()
    output.with_suffix(".jar.sha256").write_text(f"{checksum}  {output.name}\n", encoding="ascii")
    print(f"Prepared {output}")
    print(f"SHA256 {checksum}")
    print(f"Verified {len(changed)} core server class changes and the adapter and tile codec replacements.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--original", type=Path, required=True)
    parser.add_argument("--output", type=Path, default=ROOT.parent / "dist" / OUTPUT_NAME)
    args = parser.parse_args()
    build(args.original, args.output)
