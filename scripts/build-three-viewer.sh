#!/bin/sh
# Regenerate the local, lazy-loaded GLB dependencies. Normal Go builds use the checked-in bundle.
set -eu
assets="$(cd "$(dirname "$0")/../server/internal/admin/assets" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
cd "$work"
npm install --ignore-scripts --no-audit --no-fund --no-save three@0.184.0 esbuild@0.28.1
cat > viewer.js <<'JS'
export {Box3, LoadingManager, PerspectiveCamera, PMREMGenerator, Scene, Sphere, WebGLRenderer} from 'three';
export {GLTFLoader} from 'three/addons/loaders/GLTFLoader.js';
export {OrbitControls} from 'three/addons/controls/OrbitControls.js';
export {RoomEnvironment} from 'three/addons/environments/RoomEnvironment.js';
JS
node_modules/.bin/esbuild viewer.js --bundle --format=esm --minify --outfile="$assets/three-viewer.min.js"
cp node_modules/three/LICENSE "$assets/three-viewer.LICENSE.txt"
