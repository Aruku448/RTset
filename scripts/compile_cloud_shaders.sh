#!/bin/sh
# Rebuild the volumetric-cloud SPIR-V from source. The binary resources are
# committed, so this is only needed after editing the compute shaders.
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
glslangValidator=${GLSLANG:-glslangValidator}
for name in cloud_march cloud_composite; do
    "$glslangValidator" -V --target-env vulkan1.2 \
        -o "$root/src/main/resources/rtest/shaders/$name.comp.spv" \
        "$root/src/main/resources/rtest/shaders/$name.comp"
done
