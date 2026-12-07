#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Recompile the Halide kernels with the Android NDK's GLSL compiler."""

from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
from struct import iter_unpack
import subprocess
import sys


def interfaces(reflection):
    bindings = {}
    for kind in ("ssbos", "ubos"):
        for resource in reflection.get(kind, []):
            members = reflection["types"][resource["type"]]["members"]
            layout = [{key: value for key, value in member.items() if key != "name"}
                      for member in members]
            bindings[resource["set"], resource["binding"]] = (kind, layout)
    return bindings


def compile_shader(path, spirv_cross, ndk_tools):
    def reflect(shader):
        return json.loads(subprocess.check_output([spirv_cross, shader, "--reflect"]))

    original = reflect(path)
    entry, = original["entryPoints"]
    name = entry["name"]
    if entry["mode"] != "comp" or any(entry["workgroup_size_is_spec_constant_id"]):
        raise ValueError(f"Expected a fixed compute workgroup in {name}")
    if original.get("specialization_constants"):
        raise ValueError(f"Unexpected specialization constants in {name}")

    glsl = path.with_suffix(".comp")
    binary = path.with_suffix(".compatible")
    subprocess.run([spirv_cross, path, "--vulkan-semantics", "--version", "450",
                    "--rename-entry-point", name, "main", "comp", "--output", glsl],
                   check=True)
    subprocess.run([ndk_tools / "glslc", "--target-env=vulkan1.1",
                    "-fshader-stage=compute", "-O", glsl, "-o", binary],
                   check=True)
    subprocess.run([ndk_tools / "spirv-val", "--target-env", "vulkan1.1", binary],
                   check=True)
    compatible = reflect(binary)
    expected = dict(entry, name="main")
    if compatible["entryPoints"] != [expected] or compatible.get("specialization_constants"):
        raise ValueError(f"Dispatch shape changed for {name}")
    original_bindings = interfaces(original)
    for binding, layout in interfaces(compatible).items():
        if original_bindings.get(binding) != layout:
            raise ValueError(f"Descriptor layout changed for {name} at {binding}")
    return name, binary.read_bytes()


def write_source(path, shaders):
    with path.open("w") as output:
        output.write("#include <cstddef>\n#include <cstdint>\n#include <cstring>\n\n"
                     "namespace {\nconst uint32_t kShaderWords[] = {\n")
        entries = []
        offset = 0
        for name, binary in sorted(shaders):
            entries.append((name, offset, len(binary)))
            for start in range(0, len(binary), 48):
                words = iter_unpack("<I", binary[start:start + 48])
                output.write("    " + ", ".join(f"0x{word:08x}" for word, in words) + ",\n")
            offset += len(binary) // 4
        output.write("};\n\nstruct Shader { const char *name; size_t offset; size_t bytes; };\n"
                     "const Shader kShaders[] = {\n")
        for name, offset, size in entries:
            output.write(f"    {{{json.dumps(name)}, {offset}, {size}}},\n")
        output.write("""};
} // namespace

extern "C" const uint32_t *halide_vulkan_compatibility_shader(const char *name, size_t *bytes) {
    for (const auto &shader : kShaders) {
        if (std::strcmp(name, shader.name) == 0) {
            *bytes = shader.bytes;
            return kShaderWords + shader.offset;
        }
    }
    *bytes = 0;
    return nullptr;
}
""")


if __name__ == "__main__":
    directory, output, tools = map(Path, sys.argv[1:])
    dumps = sorted(directory.glob("variant-*_k*.spv"))
    if not all(any(path.name.startswith(f"variant-{v}_") for path in dumps) for v in (14, 15)):
        raise ValueError("Both Fotufilm Vulkan variants must provide SPIR-V")
    cross = os.environ.get("SPIRV_CROSS", "spirv-cross")
    with ThreadPoolExecutor(max_workers=4) as pool:
        shaders = list(pool.map(lambda path: compile_shader(path, cross, tools), dumps))
    if len({name for name, _ in shaders}) != len(shaders):
        raise ValueError("Duplicate Halide entry points")
    write_source(output, shaders)
    print(f"Prepared {len(shaders)} compatible Vulkan compute shaders")
