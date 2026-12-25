package dev.comfyfluffy.caustica.rt.entity;

import dev.comfyfluffy.caustica.client.BetterPlayerModelCompat;
import dev.comfyfluffy.caustica.client.VanillaRenderController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.SubmitNodeCollector;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RtFirstPerson {
   private static final Logger LOGGER = LoggerFactory.getLogger("Caustica");
   private static final boolean PROBE = Boolean.getBoolean("caustica.enhanced.punchyProbe");
   private static boolean collecting;
   private static final Matrix4f handProjection = new Matrix4f();
   private static boolean projectionCaptured;
   public static long capturedFrames;
   public static int triangles;
   private static long probeFrames;
   private static long probeEnabledFrames;
   private static long probeCollectingFrames;
   private static long probeGeometryFrames;
   private static long probeTris;
   private static long probeLastLog;

   public static void captureProjection(Projection projection) {
      projection.getMatrix(handProjection);
      projectionCaptured = true;
   }

   static Matrix4fc projection() {
      return projectionCaptured ? handProjection : null;
   }

   public static boolean enabled() {
      return !Boolean.getBoolean("caustica.enhanced.disablePunchyCapture")
         && RtEntities.enabled()
         && VanillaRenderController.INSTANCE.shouldCaptureRtFirstPerson()
         && BetterPlayerModelCompat.realFirstPerson();
   }

   public static boolean probe() {
      return PROBE;
   }

   public static void beginFrame() {
      RtFirstPerson.State.CAPTURE.reset();
      collecting = false;
      triangles = 0;
      projectionCaptured = false;
      if (PROBE) {
         probeFrames++;
         if (enabled()) {
            probeEnabledFrames++;
         }
      }
   }

   public static void begin() {
      collecting = true;
      RtFirstPerson.State.COLLECTOR.begin(RtFirstPerson.State.CAPTURE, false);
      RtFirstPerson.State.COLLECTOR.probeHand(PROBE);
      if (PROBE) {
         probeCollectingFrames++;
      }
   }

   public static SubmitNodeCollector collector(SubmitNodeCollector fallback) {
      return (SubmitNodeCollector)(collecting ? RtFirstPerson.State.COLLECTOR : fallback);
   }

   public static boolean collecting() {
      return collecting;
   }

   static RtEntityCapture capture() {
      return RtFirstPerson.State.CAPTURE;
   }

   private static void probeFrame() {
      if (triangles > 0) {
         probeGeometryFrames++;
         probeTris = probeTris + triangles;
      }

      long now = System.nanoTime();
      if (probeLastLog == 0L) {
         probeLastLog = now;
      } else if (now - probeLastLog < 1000000000L) {
         return;
      }

      probeLastLog = now;
      LOGGER.info(
         "[punchyProbe] frames={} enabled={} collecting={} withGeometry={} tris={} lastFrameTris={} || collector model={} cubes={} kinds={} item={} custom={} block={} outline={} ordered={}",
         new Object[]{
            probeFrames,
            probeEnabledFrames,
            probeCollectingFrames,
            probeGeometryFrames,
            probeTris,
            triangles,
            RtEntityCollector.probeModel,
            RtEntityCollector.probeModelCubes,
            RtEntityCollector.probeModelKinds,
            RtEntityCollector.probeItem,
            RtEntityCollector.probeCustomGeometry,
            RtEntityCollector.probeBlockModel,
            RtEntityCollector.probeShapeOutline,
            RtEntityCollector.probeOrdered
         }
      );
      LOGGER.info(
         "[punchyProbe:hand] attempts={} disabled={} null={} empty={} buildFull={} keyCollide={} capturedTris={} uploadedByReuse={} uploadedByAppend={}",
         new Object[]{
            RtEntities.probeHandAttempts,
            RtEntities.probeHandDisabled,
            RtEntities.probeHandNull,
            RtEntities.probeHandEmpty,
            RtEntities.probeHandBuildFull,
            RtEntities.probeHandKeyCollide,
            RtEntities.probeHandTris,
            RtEntities.probeHandReused,
            RtEntities.probeHandFallback
         }
      );
      long timedFrames = RtEntities.probeHandTimedFrames;
      LOGGER.info(
         "[punchyProbe:cost] handCaptureAndUpload avg={}us over {} frames",
         timedFrames == 0L ? 0L : RtEntities.probeHandNanos / timedFrames / 1000L,
         timedFrames
      );
      LocalPlayer player = Minecraft.getInstance().player;
      LOGGER.info(
         "[punchyProbe:state] held={} offhand={} using={} swinging={} firstPerson={}",
         new Object[]{
            player == null ? "none" : player.getMainHandItem().getItem().toString(),
            player == null ? "none" : player.getOffhandItem().getItem().toString(),
            player != null && player.isUsingItem(),
            player != null && player.swinging,
            Minecraft.getInstance().options.getCameraType().isFirstPerson()
         }
      );
      RtEntityCollector.resetProbeCounters();
      RtEntities.resetHandProbeCounters();
   }

   public static void onReload() {
      RtFirstPerson.State.COLLECTOR.clearCaches();
      RtFirstPerson.State.CAPTURE.reset();
   }

   private RtFirstPerson() {
   }

   public static void end() {
      try {
         RtFirstPerson.State.COLLECTOR.finishSubmissions();
      } finally {
         RtFirstPerson.State.COLLECTOR.probeHand(false);
         RtFirstPerson.State.COLLECTOR.begin(null, false);
         collecting = false;
      }

      triangles = RtFirstPerson.State.CAPTURE.idx.size() / 3;
      if (triangles > 0) {
         capturedFrames++;
      }

      if (PROBE) {
         probeFrame();
      }
   }

   private static final class State {
      static final RtEntityCapture CAPTURE = new RtEntityCapture();
      static final RtEntityCollector COLLECTOR = new RtEntityCollector();
   }
}
