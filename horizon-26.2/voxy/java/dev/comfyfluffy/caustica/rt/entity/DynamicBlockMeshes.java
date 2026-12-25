package dev.comfyfluffy.caustica.rt.entity;

import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vulkan.VulkanGpuTextureView;
import dev.causticavoxy.mixin.PhysicsTextureSlot;
import dev.comfyfluffy.caustica.rt.entity.RtPhysicsDebris.Body;
import dev.comfyfluffy.caustica.rt.entity.RtPhysicsDebris.Transform;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;
import dev.comfyfluffy.caustica.rt.material.RtMaterials;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import net.diebuddies.physics.IRigidBody;
import net.diebuddies.physics.Model;
import net.diebuddies.physics.PhysicsRenderable;
import net.diebuddies.physics.PhysicsWorld;
import net.diebuddies.physics.PhysicsEntity.Type;
import net.diebuddies.physics.animation.AnimationType;
import net.diebuddies.render.MainRenderer;
import net.diebuddies.util.DoublyLinkedList;
import net.fabricmc.fabric.api.client.renderer.v1.sprite.SpriteFinder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.util.ARGB;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix4f;
import org.joml.Vector3d;

public final class DynamicBlockMeshes {
   private static final Map<Model, DynamicBlockMeshes.Source> sources = new WeakHashMap<>();
   private static final Map<IRigidBody, DynamicBlockMeshes.BodyData> bodies = new WeakHashMap<>();
   private static final Map<RtPhysicsMesh, List<DynamicBlockMeshes.Part>> meshes = new WeakHashMap<>();
   private static final Map<GpuTextureView, TextureAtlas> atlases = new IdentityHashMap<>();
   private static int nextId = -800000000;
   private static long epoch = -1L;
   private static ClientLevel world;

   private DynamicBlockMeshes() {
   }

   public static void clearWorld() {
      world = null;
      bodies.clear();
      meshes.clear();
      atlases.clear();
   }

   public static synchronized void track(List<Model> models) {
      for (Model model : models) {
         if (model.mesh != null) {
            sources.putIfAbsent(model, null);
         }
      }
   }

   public static synchronized void beforeUpload(Model model) {
      if (sources.containsKey(model) && sources.get(model) == null) {
         snapshot(model);
      }
   }

   private static synchronized DynamicBlockMeshes.Source snapshot(Model model) {
      DynamicBlockMeshes.Source source = sources.get(model);
      if (source != null) {
         return source;
      } else {
         RtPhysicsMesh mesh = RtPhysicsMesh.readDebris(model.mesh);
         if (mesh == null) {
            return null;
         } else {
            source = new DynamicBlockMeshes.Source(mesh, model.mesh.colors == null ? new int[0] : model.mesh.colors.toIntArray());
            sources.put(model, source);
            return source;
         }
      }
   }

   public static void capture(MainRenderer renderer, PhysicsWorld physics, ClientLevel level) {
      RtMaterialRegistry registry = RtMaterialRegistry.INSTANCE;
      if (registry.isReady()) {
         if (world != level || epoch != registry.epoch()) {
            world = level;
            epoch = registry.epoch();
            bodies.clear();
            meshes.clear();
            atlases.clear();
            Minecraft.getInstance().getAtlasManager().forEach((id, atlas) -> atlases.put(atlas.getTextureView(), atlas));
         }

         Vector3d offset = physics.getOffset();
         DoublyLinkedList<IRigidBody> list = physics.getBodies();
         Iterator<IRigidBody> iterator = list.iterator();
         int i = 0;

         for (int count = list.size(); i < count; i++) {
            IRigidBody rigid = iterator.next();
            PhysicsRenderable entity = rigid.getEntity();
            if (entity != null && entity.type == Type.VINE && entity.info instanceof BlockState state && entity.models != null && !entity.models.isEmpty()) {
               DynamicBlockMeshes.BodyData data = bodies.get(rigid);
               if (data == null) {
                  data = assemble(entity.models, state);
                  if (data == null) {
                     continue;
                  }

                  bodies.put(rigid, data);
               }

               renderer.setTransformation(physics, rigid, entity);
               Matrix4f pose = new Matrix4f(entity.getRenderTransformation());
               float scale = entity.getDespawnScale(level);
               if (pose.isFinite()
                  && Float.isFinite(scale)
                  && !(scale <= 0.0F)
                  && (!(scale < 1.0F) || entity.getAnimationType() != AnimationType.Vanish && entity.getAnimationType() != AnimationType.Shrink_and_Vanish)) {
                  double x = offset.x + pose.m30();
                  double y = offset.y + pose.m31();
                  double z = offset.z + pose.m32();
                  pose.setTranslation(0.0F, 0.0F, 0.0F).scale(scale);
                  Transform transform = new Transform(pose, x, y, z);
                  Transform previous = data.last;
                  if (previous != null && previous.x() == x && previous.y() == y && previous.z() == z && pose.equals(previous.pose())) {
                     previous = null;
                  }

                  int color = 0xFF000000
                     | Math.round(entity.getRed() * 255.0F) << 16
                     | Math.round(entity.getGreen() * 255.0F) << 8
                     | Math.round(entity.getBlue() * 255.0F);
                  RtPhysicsDebris.frame().add(new Body(rigid, data.id, data.geometry, TextureAtlas.LOCATION_BLOCKS, color, transform, previous));
                  data.last = transform;
               }
            }
         }
      }
   }

   private static DynamicBlockMeshes.BodyData assemble(List<Model> models, BlockState state) {
      ArrayList<DynamicBlockMeshes.Part> parts = new ArrayList<>(models.size());
      int floats = 0;

      for (Model model : models) {
         if (model.mesh != null) {
            DynamicBlockMeshes.Source source = snapshot(model);
            if (source == null || !(model.textureID instanceof VulkanGpuTextureView view) || view.isClosed()) {
               return null;
            }

            RtPhysicsMesh mesh = source.mesh;
            Matrix4f transform = model.textureMatrix;
            if (transform != null) {
               float[] uv = (float[])mesh.uv().clone();

               for (int i = 0; i < uv.length; i += 2) {
                  float u = uv[i];
                  float v = uv[i + 1];
                  uv[i] = transform.m00() * u + transform.m10() * v + transform.m30();
                  uv[i + 1] = transform.m01() * u + transform.m11() * v + transform.m31();
               }

               mesh = new RtPhysicsMesh(mesh.positions(), uv, mesh.normals(), mesh.indices());
            }

            TextureAtlas atlas = atlases.get(view);
            if (atlas == null && ((PhysicsTextureSlot)(Object)RtEntityTextures.INSTANCE).causticaVoxy$slot(view.vkImageView()) == 0) {
               return null;
            }

            floats += mesh.positions().length;
            parts.add(new DynamicBlockMeshes.Part(mesh, source.colors, model, atlas, state));
         }
      }

      if (parts.isEmpty()) {
         return null;
      } else {
         float[] positions;
         if (parts.size() == 1) {
            positions = parts.getFirst().mesh.positions();
         } else {
            positions = new float[floats];
            int start = 0;

            for (DynamicBlockMeshes.Part part : parts) {
               System.arraycopy(part.mesh.positions(), 0, positions, start, part.mesh.positions().length);
               start += part.mesh.positions().length;
            }
         }

         RtPhysicsMesh geometry = new RtPhysicsMesh(positions, new float[0], new float[0], new int[0]);
         meshes.put(geometry, parts);
         return new DynamicBlockMeshes.BodyData(geometry);
      }
   }

   public static boolean append(RtPhysicsMesh geometry, RtEntityCapture capture, int bucket, int color) {
      List<DynamicBlockMeshes.Part> parts = meshes.get(geometry);
      if (parts == null) {
         return false;
      } else {
         for (DynamicBlockMeshes.Part part : parts) {
            RtPhysicsMesh mesh = part.mesh;
            VulkanGpuTextureView view = (VulkanGpuTextureView)part.model.textureID;
            int slot = part.atlas == null
               ? ((PhysicsTextureSlot)(Object)RtEntityTextures.INSTANCE).causticaVoxy$slot(view.vkImageView())
               : RtEntityTextures.INSTANCE.slotForAtlas(part.atlas.location());
            int start = capture.idx.size();
            int base = capture.verts.size() / 3;
            mesh.appendTo(capture, slot, 0, bucket, color);
            RtMaterialRegistry registry = RtMaterialRegistry.INSTANCE;
            boolean blocks = part.atlas != null && TextureAtlas.LOCATION_BLOCKS.equals(part.atlas.location());
            SpriteFinder finder = part.atlas == null ? null : part.atlas.spriteFinder();

            for (int j = start; j < capture.idx.size(); j += 3) {
               int a = capture.idx.getInt(j) - base;
               int b = capture.idx.getInt(j + 1) - base;
               int c = capture.idx.getInt(j + 2) - base;
               int prim = j / 3 * 12;
               TextureAtlasSprite sprite = finder == null
                  ? part.model.texture
                  : finder.find(
                     (mesh.uv()[2 * a] + mesh.uv()[2 * b] + mesh.uv()[2 * c]) / 3.0F,
                     (mesh.uv()[2 * a + 1] + mesh.uv()[2 * b + 1] + mesh.uv()[2 * c + 1]) / 3.0F
                  );
               boolean glass = RtMaterials.clearGlass(part.state) || RtMaterials.refractive(part.state, part.model.translucent);
               int material = blocks
                  ? registry.requireSnapshot().resolve(sprite, part.state, glass)
                  : registry.resolveEntitySprite(sprite, part.model.translucent);
               capture.prim.set(prim + 8, Float.intBitsToFloat(material));
               if (part.colors.length == mesh.positions().length / 3) {
                  vertexColors(capture, prim, color, part.colors[a], part.colors[b], part.colors[c]);
               }
            }
         }

         return true;
      }
   }

   private static void vertexColors(RtEntityCapture capture, int prim, int tint, int a, int b, int c) {
      int first = ARGB.multiply(tint, ARGB.fromABGR(a));
      int second = ARGB.multiply(tint, ARGB.fromABGR(b));
      int third = ARGB.multiply(tint, ARGB.fromABGR(c));
      capture.prim.set(prim + 4, ARGB.red(first) / 255.0F);
      capture.prim.set(prim + 5, ARGB.green(first) / 255.0F);
      capture.prim.set(prim + 6, ARGB.blue(first) / 255.0F);
      int flags = 0;
      if (((first ^ second | first ^ third) & 16777215) != 0) {
         flags |= 1024;
         capture.prim.set(prim + 3, Float.intBitsToFloat(second & 16777215));
         capture.prim.set(prim + 11, Float.intBitsToFloat(third & 16777215));
      }

      int alpha = ARGB.alpha(first) | ARGB.alpha(second) << 8 | ARGB.alpha(third) << 16;
      if (alpha != 16777215) {
         flags |= 512;
         capture.prim.set(prim + 10, Float.intBitsToFloat(alpha));
      }

      capture.prim.set(prim + 9, Float.intBitsToFloat(flags));
   }

   private static final class BodyData {
      final int id = DynamicBlockMeshes.nextId--;
      final RtPhysicsMesh geometry;
      Transform last;

      BodyData(RtPhysicsMesh geometry) {
         this.geometry = geometry;
      }
   }

   private record Part(RtPhysicsMesh mesh, int[] colors, Model model, TextureAtlas atlas, BlockState state) {
   }

   private record Source(RtPhysicsMesh mesh, int[] colors) {
   }
}
