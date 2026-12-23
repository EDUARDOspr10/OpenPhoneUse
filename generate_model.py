import trimesh
import numpy as np

meshes = []
base = trimesh.creation.box(extents=[12, 12, 0.8])
meshes.append(base)

spire = trimesh.creation.cone(radius=2.0, height=15.0, sections=16)
spire.apply_translation([0, 0, 7.5])
meshes.append(spire)

for i in range(6):
    angle = i * (2 * np.pi / 6)
    x = 4.5 * np.cos(angle)
    y = 4.5 * np.sin(angle)
    box = trimesh.creation.box(extents=[1.2, 1.2, 6.0])
    box.apply_translation([x, y, 3.5])
    meshes.append(box)

scene = trimesh.util.concatenate(meshes)
scene.export('/sdcard/Download/modelo_3d_v2.glb')
print("Model saved successfully!")
