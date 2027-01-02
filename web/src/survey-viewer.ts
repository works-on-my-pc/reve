import * as T from "three";
import { OrbitControls } from "three/addons/controls/OrbitControls.js";
import { GLTFLoader } from "three/addons/loaders/GLTFLoader.js";

// Repack the workflow's single embedded buffer in memory. GLTFLoader would
// otherwise fetch a data: URI, which requires a wider connect-src policy.
function embeddedGLB(data: ArrayBuffer) {
  const doc = JSON.parse(new TextDecoder().decode(data));
  const buffer = doc.buffers?.[0];
  const prefix = "data:application/octet-stream;base64,";
  if (doc.buffers?.length !== 1 || !buffer.uri?.startsWith(prefix) || doc.images?.length)
    throw Error("Expected standalone glTF");
  const raw = atob(buffer.uri.slice(prefix.length));
  if (raw.length !== buffer.byteLength) throw Error("Incomplete glTF");
  delete buffer.uri;
  const json = new TextEncoder().encode(JSON.stringify(doc));
  const align = (n: number) => 4 * Math.ceil(n / 4);
  const start = 20 + align(json.length);
  const bytes = new Uint8Array(start + 8 + align(raw.length));
  const header = new DataView(bytes.buffer);
  [0x46546c67, 2, bytes.length, start - 20, 0x4e4f534a].forEach((n, i) => header.setUint32(i * 4, n, true));
  bytes.fill(32, 20, start);
  bytes.set(json, 20);
  header.setUint32(start, align(raw.length), true);
  header.setUint32(start + 4, 0x004e4942, true);
  for (let i = 0; i < raw.length; i++) bytes[start + 8 + i] = raw.charCodeAt(i);
  return bytes.buffer;
}

export type InspectionPoint = { part: string; position?: number[] };
const partName = (o: T.Object3D): string => o.userData.name ?? o.name;
const rooms = (o: T.Object3D): string[] => o.userData.rooms ?? [];
const floor = (o: T.Object3D): string => String(o.userData.floor ?? "");

// The host owns fetching, branding and durable annotations. Highlights never
// modify the model or its materials and never count as evidence.
export async function inspect(
  canvas: HTMLCanvasElement,
  data: ArrayBuffer,
  select: (point: InspectionPoint) => void,
) {
  const manager = new T.LoadingManager();
  manager.setURLModifier(() => {
    throw Error("External asset");
  });
  const model = await new GLTFLoader(manager).parseAsync(embeddedGLB(data), "");
  const scene = model.scene;
  const parts: T.Mesh[] = [];
  const cameras: T.PerspectiveCamera[] = [];
  scene.traverse((object) => {
    if (object instanceof T.Mesh) {
      if (!object.geometry.attributes.normal) object.geometry.computeVertexNormals();
      parts.push(object);
    } else if (object instanceof T.PerspectiveCamera) cameras.push(object);
  });
  if (!parts.length) throw Error("Empty model");
  const renderer = new T.WebGLRenderer({ canvas, antialias: true, alpha: true });
  renderer.setPixelRatio(Math.min(devicePixelRatio, 2));
  const camera = new T.PerspectiveCamera(45, 1, 0.01, 10000);
  const controls = new OrbitControls(camera, canvas);
  const light = new T.DirectionalLight(0xffffff, 2);
  light.position.set(4, 8, 2);
  scene.add(light, new T.HemisphereLight(0xffffff, 0xe0e2ed, 2));
  const highlight = new T.BoxHelper(parts[0], 0xc05407);
  highlight.material.depthTest = false;
  highlight.renderOrder = 1;
  highlight.visible = false;
  scene.add(highlight);
  let selected: T.Mesh | undefined;
  let level = "",
    room = "",
    height = 1;
  let photo = -1,
    aspect = 0;
  const scoped = () =>
    parts.filter((p) => (!level || floor(p) === level) && (!room || rooms(p).includes(room)));
  const bounds = () => {
    const box = new T.Box3();
    for (const p of scoped()) box.expandByObject(p);
    return box;
  };
  function render() {
    highlight.visible = !!selected?.visible;
    renderer.render(scene, camera);
  }
  function resize() {
    const w = canvas.clientWidth,
      h = canvas.clientHeight;
    if (!w || !h) return;
    renderer.setSize(w, h, false);
    // Fit the calibrated photo inside the canvas without changing its FOV.
    const ratio = photo >= 0 && aspect ? aspect : w / h;
    const width = Math.min(w, h * ratio),
      depth = Math.min(h, w / ratio);
    renderer.setViewport((w - width) / 2, (h - depth) / 2, width, depth);
    camera.aspect = ratio;
    camera.updateProjectionMatrix();
    render();
  }
  const clip = new T.Plane(new T.Vector3(0, -1, 0), 0);
  function display() {
    const set = new Set(scoped());
    const box = bounds();
    clip.constant = box.min.y + height * (box.max.y - box.min.y);
    renderer.clippingPlanes = height < 1 ? [clip] : [];
    for (const p of parts) p.visible = set.has(p);
    render();
  }
  function view(index = -1, plan = false, ratio = 0) {
    const source = cameras[index];
    photo = source ? index : -1;
    aspect = ratio;
    controls.enabled = !source;
    camera.fov = source?.fov ?? 45;
    if (source) {
      camera.position.copy(source.getWorldPosition(new T.Vector3()));
      camera.quaternion.copy(source.getWorldQuaternion(new T.Quaternion()));
    } else {
      const box = bounds(),
        center = box.getCenter(new T.Vector3());
      const radius = Math.max(box.getSize(new T.Vector3()).length(), 1);
      camera.position
        .copy(center)
        .addScaledVector(
          plan ? new T.Vector3(0, 1.4, 0.001) : new T.Vector3(0.8, 0.8, 0.8),
          radius / Math.min(1, canvas.clientWidth / Math.max(1, canvas.clientHeight)),
        );
      controls.target.copy(center);
      controls.update();
    }
    resize();
  }
  function mark(part: string) {
    selected = parts.find((p) => partName(p) === part);
    if (selected) highlight.setFromObject(selected);
    render();
  }
  let down: T.Vector2 | undefined;
  function start(e: PointerEvent) {
    down = new T.Vector2(e.clientX, e.clientY);
  }
  function pick(e: MouseEvent) {
    if (!down || down.distanceTo(new T.Vector2(e.clientX, e.clientY)) > 5) return;
    const b = canvas.getBoundingClientRect();
    const frame = renderer.getViewport(new T.Vector4());
    const ray = new T.Raycaster();
    const pos = new T.Vector2(
      ((e.clientX - b.left - frame.x) / frame.z) * 2 - 1,
      1 - ((e.clientY - b.top - frame.y) / frame.w) * 2,
    );
    if (Math.max(Math.abs(pos.x), Math.abs(pos.y)) > 1) return;
    ray.setFromCamera(pos, camera);
    const hit = ray
      .intersectObjects(parts, false)
      .find((h) => h.object.visible && (height === 1 || clip.distanceToPoint(h.point) >= 0));
    if (hit) {
      const part = partName(hit.object);
      mark(part);
      select({ part, position: hit.point.toArray() });
    }
  }
  const observer = new ResizeObserver(resize);
  observer.observe(canvas);
  controls.addEventListener("change", render);
  canvas.addEventListener("pointerdown", start);
  canvas.addEventListener("click", pick);
  view();
  return {
    view,
    mark,
    photos: cameras.map((c) => String(c.userData.photo ?? partName(c).replace(/^Photo[ _]/, ""))),
    floors: [...new Set(parts.map(floor).filter(Boolean))].sort((a, b) => +a - +b),
    rooms: (level: string) =>
      [...new Set(parts.filter((p) => !level || floor(p) === level).flatMap(rooms))].sort(),
    parts: () => scoped().map(partName).sort(),
    filter(f: string, r: string) {
      level = f;
      room = r;
      display();
      view();
    },
    cut(value: number) {
      height = value;
      display();
    },
    dispose() {
      observer.disconnect();
      canvas.removeEventListener("pointerdown", start);
      canvas.removeEventListener("click", pick);
      controls.dispose();
      highlight.dispose();
      for (const part of parts) {
        part.geometry.dispose();
        for (const m of [part.material].flat()) m.dispose();
      }
      renderer.dispose();
    },
  };
}
