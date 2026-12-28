package dev.mcoo.irisaddon;

import com.mojang.blaze3d.opengl.GlStateManager;
import org.lwjgl.opengl.GL20;

/** Locations belong to one link result, even when the sources only differ by
 * a define. The fixture path can compile out the whole editor water solver. */
final class BeamProgram {
    final int id;
    final int uniformViewProj;
    final int uniformApex;
    final int uniformSideScaled;
    final int uniformSide2Scaled;
    final int uniformAxisScaled;
    final int uniformSceneDepth;
    final int uniformMirrorPass;
    final int uniformMirrorData;
    final int uniformMirrorTiles;
    final int uniformHdrCapture;
    final int uniformFullDepth;
    final int uniformPromoteFullDepth;
    final int uniformVoxelTex;
    final int uniformHasVoxelGrid;
    final int uniformCamMinusVoxelMin;
    final int uniformVoxelSize;
    final int uniformTexelBase;
    final int uniformOccCutTex;
    final int uniformOccCol1Tex;
    final int uniformOccCol2Tex;
    final int uniformSceneColor;
    final int uniformInvView;
    final int uniformSurfaceLightEnabled;
    final int uniformSurfaceLightIntensity;
    final int uniformWorldOriginCamRel;
    final int uniformLaserStartRadius;
    final int startSurface;
    final int startDivider;
    final int endSurface;
    final int endDivider;
    final int uniformLaserCoreIntensity;
    final int uniformLaserBloomGain;
    final int uniformResolution;
    final int uniformReverseZ;
    final int uniformInvProj;
    final int uniformFogColor;
    final int uniformSoftDepth;
    final int uniformIntensity;
    final int uniformMaxOpacity;
    final int uniformEmitter;
    final int uniformPhotometry;
    final int uniformBoundary;
    final int uniformProfile;
    final int uniformEdgeSharpness;
    final int uniformHasOcclusion;
    final int uniformAxis;
    final int uniformSide;
    final int uniformSide2;
    final int uniformCosHalf;
    final int uniformTanHalf;
    final int uniformConeLen;
    final int uniformAxialStart;
    final int uniformAxialOrigin;
    final int uniformBrightness;
    final int uniformBaseColor;
    final int uniformTime;
    final int uniformWaterScatterBoost;
    final int uniformBeamUnderwater;
    final int uniformHasClipPlane;
    final int uniformClipPlane;
    final int uniformHasClipPlane2;
    final int uniformClipPlane2;
    final int uniformGlassInterior;
    final int uniformCamWorld;
    final int uniformAxialPathOffset;
    final int uniformTotalRange;
    final int uniformApertureRadius;
    final int uniformNormOverride;
    final int uniformAspectY;

    static BeamProgram create(String vertex, String fragment, boolean fixture) {
        String label = fixture ? "mcoo_iris_fixture" : "mcoo_iris_beam";
        if (fixture) {
            vertex = defineFixture(vertex);
            fragment = defineFixture(fragment);
        }
        int vs = GlShaders.compile(GL20.GL_VERTEX_SHADER, label + ".vsh", vertex);
        int fs;
        try {
            fs = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, label + ".fsh", fragment);
        } catch (RuntimeException failure) {
            GlStateManager.glDeleteShader(vs);
            throw failure;
        }
        int program = GlShaders.link(label, vs, fs);
        try {
            return new BeamProgram(program, fixture);
        } catch (RuntimeException failure) {
            GlStateManager.glDeleteProgram(program);
            throw failure;
        }
    }

    private static String defineFixture(String shader) {
        int start = shader.indexOf('\n') + 1;
        return shader.substring(0, start) + "#define MCOO_FIXTURE 1\n" + shader.substring(start);
    }

    private BeamProgram(int program, boolean fixture) {
        id = program;
        uniformEmitter = GL20.glGetUniformLocation(program, "uEmitter");
        uniformPhotometry = GL20.glGetUniformLocation(program, "uPhotometry");
        uniformBoundary = GL20.glGetUniformLocation(program, "uBoundary");
        uniformViewProj = GL20.glGetUniformLocation(program, "uViewProj");
        uniformApex = GL20.glGetUniformLocation(program, "uApex");
        uniformSideScaled = GL20.glGetUniformLocation(program, "uSideScaled");
        uniformSide2Scaled = GL20.glGetUniformLocation(program, "uSide2Scaled");
        uniformAxisScaled = GL20.glGetUniformLocation(program, "uAxisScaled");

        uniformSceneDepth = GL20.glGetUniformLocation(program, "uSceneDepth");
        uniformMirrorPass = GL20.glGetUniformLocation(program, "uMirrorPass");
        startSurface = GL20.glGetUniformLocation(program, "uStartSurface");
        startDivider = GL20.glGetUniformLocation(program, "uStartDivider");
        endSurface = GL20.glGetUniformLocation(program, "uEndSurface");
        endDivider = GL20.glGetUniformLocation(program, "uEndDivider");
        uniformLaserStartRadius = GL20.glGetUniformLocation(program, "uLaserStartRadius");
        uniformLaserCoreIntensity = GL20.glGetUniformLocation(program, "uLaserCoreIntensity");
        uniformLaserBloomGain = GL20.glGetUniformLocation(program, "uLaserBloomGain");
        uniformHdrCapture = GL20.glGetUniformLocation(program, "uHdrCapture");
        uniformMirrorData = GL20.glGetUniformLocation(program, "uMirrorData");
        uniformMirrorTiles = GL20.glGetUniformLocation(program, "uMirrorTiles");
        uniformFullDepth = GL20.glGetUniformLocation(program, "uFullDepth");
        uniformPromoteFullDepth = GL20.glGetUniformLocation(program, "uPromoteFullDepth");
        uniformVoxelTex = GL20.glGetUniformLocation(program, "uVoxelTex");
        uniformHasVoxelGrid = GL20.glGetUniformLocation(program, "uHasVoxelGrid");
        uniformCamMinusVoxelMin = GL20.glGetUniformLocation(program, "uCamMinusVoxelMin");
        uniformVoxelSize = GL20.glGetUniformLocation(program, "uVoxelSize");
        uniformTexelBase = GL20.glGetUniformLocation(program, "uTexelBase");
        uniformOccCutTex = GL20.glGetUniformLocation(program, "uOccCutTex");
        uniformOccCol1Tex = GL20.glGetUniformLocation(program, "uOccCol1Tex");
        uniformOccCol2Tex = GL20.glGetUniformLocation(program, "uOccCol2Tex");
        uniformSceneColor = GL20.glGetUniformLocation(program, "uSceneColor");
        uniformInvView = GL20.glGetUniformLocation(program, "uInvView");
        uniformSurfaceLightEnabled = GL20.glGetUniformLocation(program, "uSurfaceLightEnabled");
        uniformSurfaceLightIntensity = GL20.glGetUniformLocation(program, "uSurfaceLightIntensity");
        uniformWorldOriginCamRel = GL20.glGetUniformLocation(program, "uWorldOriginCamRel");
        uniformResolution = GL20.glGetUniformLocation(program, "uResolution");
        uniformReverseZ = GL20.glGetUniformLocation(program, "uReverseZ");
        uniformInvProj = GL20.glGetUniformLocation(program, "uInvProj");
        uniformFogColor = GL20.glGetUniformLocation(program, "uFogColor");
        uniformSoftDepth = GL20.glGetUniformLocation(program, "uSoftDepth");
        uniformIntensity = GL20.glGetUniformLocation(program, "uIntensity");
        uniformMaxOpacity = GL20.glGetUniformLocation(program, "uMaxOpacity");
        uniformProfile = GL20.glGetUniformLocation(program, "uProfile");
        uniformEdgeSharpness = GL20.glGetUniformLocation(program, "uEdgeSharpness");
        uniformHasOcclusion = GL20.glGetUniformLocation(program, "uHasOcclusion");
        uniformAxis = GL20.glGetUniformLocation(program, "uAxis");
        uniformSide = GL20.glGetUniformLocation(program, "uSide");
        uniformSide2 = GL20.glGetUniformLocation(program, "uSide2");
        uniformCosHalf = GL20.glGetUniformLocation(program, "uCosHalf");
        uniformTanHalf = GL20.glGetUniformLocation(program, "uTanHalf");
        uniformConeLen = GL20.glGetUniformLocation(program, "uConeLen");
        uniformAxialStart = GL20.glGetUniformLocation(program, "uAxialStart");
        uniformAxialOrigin = GL20.glGetUniformLocation(program, "uAxialOrigin");
        uniformBrightness = GL20.glGetUniformLocation(program, "uBrightness");
        uniformBaseColor = GL20.glGetUniformLocation(program, "uBaseColor");
        uniformTime = GL20.glGetUniformLocation(program, "uTime");
        uniformWaterScatterBoost = GL20.glGetUniformLocation(program, "uWaterScatterBoost");
        uniformBeamUnderwater = GL20.glGetUniformLocation(program, "uBeamUnderwater");
        uniformHasClipPlane = GL20.glGetUniformLocation(program, "uHasClipPlane");
        uniformClipPlane = GL20.glGetUniformLocation(program, "uClipPlane");
        uniformHasClipPlane2 = GL20.glGetUniformLocation(program, "uHasClipPlane2");
        uniformClipPlane2 = GL20.glGetUniformLocation(program, "uClipPlane2");
        uniformGlassInterior = GL20.glGetUniformLocation(program, "uGlassInterior");
        uniformCamWorld = GL20.glGetUniformLocation(program, "uCamWorld");
        uniformAxialPathOffset = GL20.glGetUniformLocation(program, "uAxialPathOffset");
        uniformTotalRange = GL20.glGetUniformLocation(program, "uTotalRange");
        uniformApertureRadius = GL20.glGetUniformLocation(program, "uApertureRadius");
        uniformNormOverride = GL20.glGetUniformLocation(program, "uNormOverride");
        uniformAspectY = GL20.glGetUniformLocation(program, "uAspectY");

        if (program <= 0) {
            throw new IllegalStateException("VolumetricBeamRenderer program creation failed");
        }
        if ((!fixture && (uniformEmitter < 0 || uniformPhotometry < 0 || uniformBoundary < 0))
                || uniformViewProj < 0 || uniformApex < 0 || uniformSideScaled < 0
                || uniformSide2Scaled < 0 || uniformAxisScaled < 0
                || uniformSceneDepth < 0 || uniformFullDepth < 0 || uniformVoxelTex < 0
                || uniformHasVoxelGrid < 0 || uniformCamMinusVoxelMin < 0
                || uniformVoxelSize < 0 || uniformTexelBase < 0
                || uniformOccCutTex < 0 || uniformOccCol1Tex < 0
                || uniformOccCol2Tex < 0 || uniformLaserBloomGain < 0 || uniformResolution < 0 || uniformReverseZ < 0
                || uniformInvProj < 0 || uniformFogColor < 0 || uniformSoftDepth < 0
                || startSurface < 0 || startDivider < 0 || endSurface < 0 || endDivider < 0
                || uniformLaserStartRadius < 0 || uniformLaserCoreIntensity < 0 || uniformIntensity < 0 || uniformMaxOpacity < 0 || uniformProfile < 0 || uniformEdgeSharpness < 0
                || uniformHasOcclusion < 0 || uniformAxis < 0 || uniformSide < 0
                || uniformSide2 < 0 || uniformCosHalf < 0 || uniformTanHalf < 0
                || uniformConeLen < 0 || uniformAxialStart < 0 || uniformAxialOrigin < 0
                || uniformBrightness < 0 || uniformBaseColor < 0
                || uniformTime < 0 || uniformWaterScatterBoost < 0 || uniformBeamUnderwater < 0
                || uniformHasClipPlane < 0 || uniformClipPlane < 0
                || uniformHasClipPlane2 < 0 || uniformClipPlane2 < 0
                || uniformGlassInterior < 0 || uniformCamWorld < 0
                || uniformAxialPathOffset < 0 || uniformTotalRange < 0
                || uniformNormOverride < 0 || uniformAspectY < 0
                || uniformSceneColor < 0 || uniformInvView < 0
                || uniformSurfaceLightEnabled < 0 || uniformSurfaceLightIntensity < 0
                || uniformWorldOriginCamRel < 0) {
            throw new IllegalStateException("VolumetricBeamRenderer shader uniform missing");
        }
    }
}
