import {
  Box3, GLTFLoader, LoadingManager, OrbitControls, PerspectiveCamera, PMREMGenerator,
  RoomEnvironment, Scene, Sphere, WebGLRenderer,
} from './three-viewer.min.js';

function validateModel(bytes) {
  const view = new DataView(bytes);
  const uint = offset => view.getUint32(offset, true);
  if (uint(0) !== 0x46546c67 || uint(4) !== 2 || uint(8) !== bytes.byteLength ||
      uint(16) !== 0x4e4f534a || uint(12) % 4 !== 0) throw new Error('Invalid GLB 2.0');
  const json = JSON.parse(new TextDecoder().decode(new Uint8Array(bytes, 20, uint(12))));
  for (const resources of [json.buffers, json.images]) {
    for (const resource of resources || []) {
      if (resource.uri !== undefined && !resource.uri.startsWith('data:')) {
        throw new Error('External GLB resource');
      }
    }
  }
}

export async function showModel(stage, url, signal) {
  const response = await fetch(url, {signal});
  if (!response.ok) throw new Error('Model unavailable');
  const bytes = await response.arrayBuffer();
  validateModel(bytes);
  const manager = new LoadingManager();
  // GLTFLoader creates blob URLs for images in the binary chunk.
  manager.setURLModifier(uri => {
    if (uri.startsWith('data:') || uri.startsWith('blob:')) return uri;
    throw new Error('External GLB resource');
  });
  const {scene: model} = await new GLTFLoader(manager).parseAsync(bytes, '');
  signal.throwIfAborted();
  const bounds = new Box3().setFromObject(model).getBoundingSphere(new Sphere());
  if (!Number.isFinite(bounds.radius) || bounds.radius <= 0) throw new Error('Empty model');
  const {center, radius} = bounds;
  const renderer = new WebGLRenderer({antialias: true, alpha: true});
  const canvas = renderer.domElement;
  let controls, observer, environment;
  function dispose() {
    observer?.disconnect();
    controls?.dispose();
    environment?.dispose();
    renderer.dispose();
    renderer.forceContextLoss();
  }
  try {
    stage.append(canvas);
    renderer.setPixelRatio(Math.min(window.devicePixelRatio, 2));
    const scene = new Scene();
    scene.add(model);
    const room = new RoomEnvironment();
    const pmrem = new PMREMGenerator(renderer);
    environment = pmrem.fromScene(room);
    pmrem.dispose();
    room.dispose();
    scene.environment = environment.texture;

    const camera = new PerspectiveCamera(45, 1, radius / 10000, radius * 1000);
    controls = new OrbitControls(camera, canvas);
    controls.target.copy(center);
    controls.minDistance = radius * 0.001;
    controls.maxDistance = radius * 100;
    const render = () => renderer.render(scene, camera);
    let distance;
    function resize() {
      const width = canvas.clientWidth, height = canvas.clientHeight;
      if (!width || !height) return;
      renderer.setSize(width, height, false);
      camera.aspect = width / height;
      camera.updateProjectionMatrix();
      const halfAngle = Math.atan(Math.tan(Math.PI / 8) * Math.min(camera.aspect, 1));
      const fit = 1.1 * radius / Math.sin(halfAngle);
      if (distance) {
        camera.position.sub(controls.target).multiplyScalar(fit / distance).add(controls.target);
      } else {
        camera.position.set(1, 0.6, 2).setLength(fit).add(center);
      }
      distance = fit;
      controls.update();
      render();
    }
    resize();
    controls.addEventListener('change', render);
    observer = new ResizeObserver(resize);
    observer.observe(canvas);
    signal.addEventListener('abort', dispose, {once: true});
  } catch (error) {
    dispose();
    throw error;
  }
}
