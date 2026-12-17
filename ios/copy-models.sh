#!/bin/sh
set -eu

destination="${TARGET_BUILD_DIR}/${UNLOCALIZED_RESOURCES_FOLDER_PATH}/Models"
mkdir -p "$destination"

for model in det_500m.onnx minifasnet_v2.onnx edgeface_xxs.onnx; do
    source="${SRCROOT}/Models/$model"
    if [ ! -f "$source" ]; then
        source="${SRCROOT}/../app/src/main/assets/models/$model"
    fi
    if [ -f "$source" ]; then
        cp "$source" "$destination/$model"
    else
        rm -f "$destination/$model"
        printf 'warning: Missing %s; see the root README.md for local model setup.\n' "$model"
    fi
done
