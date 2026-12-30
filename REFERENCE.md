# Clair de Mcoo · 光照与渲染参考文献

[灯光](#光源辐射量与采样) · [体素](#光束遮挡与体素遍历) · [实体阴影](#实体阴影皮肤外层与动画) · [玻璃](#反射折射与棱镜) · [金属](#材质金属反射与镜面) · [散射](#光照与空气散射) · [后处理](#深度重建和后处理) · [渲染接口](#iris-渲染管线与图形接口) · [延伸阅读](#延伸阅读)

这里按一束光从灯具到画面的路径整理资料。想查穿墙与漏光，先看体素遍历和实体投影。想查玻璃、棱镜或金属反光，先看介质边界和材质编码。拍摄时出现光晕重叠或高光丢失，可以直接看最后的合成与摄影接口。

**阅读约定**　每节的「项目」链接指向本仓库实现或测试。论文、教材和接口规范解释相应的原理与数据约定。标为「对照」或「延伸阅读」的资料介绍其他可选方法。具体算法、参数和限制以代码与对应版本的实测记录为准。

## 光源、辐射量与采样

光束张角决定照到哪里，灯具的径向分布决定中心和边缘有多亮。比较两种光束时，应固定射程、观察距离和曝光。面光源还要考虑发光面的范围，不能单凭中心亮度判断阴影边缘的宽度。

- Pharr、Jakob、Humphreys（2023），《Physically Based Rendering》第四版（下称 PBRT 4e）· [辐射度学](https://pbr-book.org/4ed/Radiometry,_Spectra,_and_Color/Radiometry) · [点光源与聚光灯](https://pbr-book.org/4ed/Light_Sources/Point_Lights) · [面光源](https://pbr-book.org/4ed/Light_Sources/Area_Lights) · [光源采样](https://pbr-book.org/4ed/Light_Sources/Light_Sampling)
- RP Photonics Encyclopedia · [辐照度](https://www.rp-photonics.com/irradiance.html)描述落在单位面积上的辐射通量，[辐亮度](https://www.rp-photonics.com/radiance.html)还区分传播方向。[光度学](https://www.rp-photonics.com/photometry.html)和 CIE 的[明视觉光谱光效率函数](https://cie.co.at/datatable/cie-spectral-luminous-efficiency-photopic-vision)说明按人眼视觉响应加权的含义。Clair 的亮度滑块使用相对值。
- Kajiya（1986），[The Rendering Equation](https://doi.org/10.1145/15886.15902)。直接光与间接光的统一描述。对照 Goral 等（1984），[Modeling the Interaction of Light Between Diffuse Surfaces](https://doi.org/10.1145/800031.808601)，可区分表面自身颜色与其他表面反射过来的颜色。
- Vogel（1979），[A Better Way to Construct the Sunflower Head](https://doi.org/10.1016/0025-5564%2879%2990080-4)。黄金角排列的几何来源。Cook（1986），[Stochastic Sampling in Computer Graphics](https://doi.org/10.1145/7529.8927)，讨论如何在有限样本下控制混叠。
- 项目 · [光束截面和强度分布](src/main/java/dev/mcoo/irisaddon/BeamProfile.java) · [灯具与出光方向](src/main/java/dev/mcoo/irisaddon/SearchlightGeometry.java) · [次级光束的圆盘采样](src/main/java/dev/mcoo/irisaddon/OpticalRaySampling.java) · [方向、波段和路径预算](src/main/java/dev/mcoo/irisaddon/OpticalRayTracer.java) · [世界光源的距离衰减](src/main/java/dev/mcoo/irisaddon/WorldLightFalloff.java)

## 光束遮挡与体素遍历

Clair 逐格检查光路上的方块、染色玻璃和水面。从 6.0.5 起，射线遇到整段空气时可以直接跳到下一个区块段边界。下列两篇论文分别介绍逐格遍历和分层跳过空区域的原理。

- John Amanatides、Andrew Woo（1987），[A Fast Voxel Traversal Algorithm for Ray Tracing](https://diglib.eg.org/items/60c72224-00f3-416d-9952-ee41e8c408da)，Eurographics。[DOI](https://doi.org/10.2312/egtp.19871000)
- Ken Museth（2014），[Hierarchical Digital Differential Analyzer for Efficient Ray-Marching in OpenVDB](https://www.museth.org/Ken/Publications_files/Museth_SIG14.pdf)，SIGGRAPH Talks。[DOI](https://doi.org/10.1145/2614106.2614136)
- 项目记录 · [6.0.5 光束遮挡与空区块段跨越](https://github.com/RSEGordon/Clair-de-Mcoo/blob/v6.0.5/docs/release-6.0.5.md) · [五档性能测试与画面对照](https://github.com/RSEGordon/Clair-de-Mcoo/blob/v6.0.5/docs/occlusion-performance-6.0.5-rc.3.md)

### 边界交点、空段与局部模型

同一条射线恰好经过方块棱角时，两个轴可能同时跨格。若只推进一个轴，就有可能把只接触边缘的格子误判为遮挡物。遇到台阶、栅栏等局部模型时，还要继续判断格子内部的占用。

- Williams、Barrus、Morley、Shirley（2005），[An Efficient and Robust Ray–Box Intersection Algorithm](https://doi.org/10.1145/1198555.1198748)。对照 PBRT 4e 的[射线参数化](https://pbr-book.org/4ed/Geometry_and_Transformations/Rays)和[轴对齐包围盒](https://pbr-book.org/4ed/Geometry_and_Transformations/Bounding_Boxes)，检查零方向分量、负方向和区间端点。
- David Eberly，[Intersection of a Line and a Cone](https://www.geometrictools.com/Documentation/IntersectionLineCone.pdf)。光锥与观察射线的交段还需受灯口、射程和场景深度约束。Amanatides（1984）的 [Ray Tracing with Cones](https://doi.org/10.1145/800031.808589) 则探讨用锥体表示一束相邻射线，两种圆锥的用途不同。
- [OpenVDB Overview](https://www.openvdb.org/documentation/doxygen/overview.html) · 对照分层体数据中的节点、叶块和背景值。Clair 针对 Minecraft 区块段维护占用标记和远灯页表。
- 项目 · [模型体素化](src/main/java/dev/mcoo/irisaddon/BlockModelVoxelizer.java) · [16³ 局部占用与并轴推进](src/main/java/dev/mcoo/irisaddon/MicroVoxelRay.java) · [GPU 遮挡遍历](src/main/resources/assets/clair_de_mcoo/shaders/beam/occlusion.fsh) · [空段标记](src/main/java/dev/mcoo/irisaddon/EmptyVoxelSections.java) · [远灯分页](src/main/java/dev/mcoo/irisaddon/LampVoxelPages.java) · [边界回归用例](src/microCheck/java/dev/mcoo/irisaddon/MicroVoxelRayChecks.java)

## 实体阴影、皮肤外层与动画

从灯的位置看，决定一块表面能否接到光的是光路上最近的有效遮挡。透明皮肤要先判断纹理覆盖；带动画的手持物还要让画面和投影使用同一帧的姿势。这两类问题都可能表现为多出一块阴影。

- Williams（1978），[Casting Curved Shadows on Curved Surfaces](https://doi.org/10.1145/800248.807402)。深度阴影图的基本方法。Reeves、Salesin、Cook（1987），[Rendering Antialiased Shadows with Depth Maps](https://doi.org/10.1145/37401.37435)，解释先比较可见性再做区域平均的含义。
- GPU Gems · [Shadow Map Antialiasing](https://developer.nvidia.com/gpugems/gpugems/part-ii-lighting-and-shadows/chapter-11-shadow-map-antialiasing)。对照 GPU Gems 3 的 [Summed-Area Variance Shadow Maps](https://developer.nvidia.com/gpugems/gpugems3/part-ii-light-and-shadows/chapter-8-summed-area-variance-shadow-maps)，区分遮挡边缘的采样误差和光源面积造成的半影。
- 项目 · [灯光空间的实体深度](src/main/java/dev/mcoo/irisaddon/EntityModelShadowPass.java) · [贴图透明度与裁切](src/main/java/dev/mcoo/irisaddon/SkinCutout.java) · [皮肤投影掩码](src/main/java/dev/mcoo/irisaddon/SkinShadowMask.java) · [回放的玩家部件](src/main/java/dev/mcoo/irisaddon/vector/PlayerShadowParts.java) · [裁切测试](src/microCheck/java/dev/mcoo/irisaddon/SkinCutoutChecks.java)
- 兼容性实测 · [6.0.4 皮肤第二层投影](docs/release-6.0.4.md)对照 [3D Skin Layers](https://modrinth.com/mod/3dskinlayers) 的立体与平面外层。[6.0.6 望远镜重影](docs/release-6.0.6.md)记录了 [EMF](https://modrinth.com/mod/entity-model-features) 和 [Fresh Animations Player](https://modrinth.com/resourcepack/fa-player-extension) 下的复测，姿势复用见 [SpyglassPoses](src/main/java/dev/mcoo/irisaddon/SpyglassPoses.java)。

## 反射、折射与棱镜

### 界面方向和能量分配

- Whitted（1980），[An Improved Illumination Model for Shaded Display](https://doi.org/10.1145/358876.358882)。用反射和透射分支组织光线递归。项目对路径数量和深度设置上限，不能把反射次数直接当作全部光路的数量。
- PBRT 4e · [Specular Reflection and Transmission](https://pbr-book.org/4ed/Reflection_Models/Specular_Reflection_and_Transmission) · [Dielectric BSDF](https://pbr-book.org/4ed/Reflection_Models/Dielectric_BSDF)。RP Photonics · [斯涅尔定律](https://www.rp-photonics.com/refraction.html) · [菲涅耳方程](https://www.rp-photonics.com/fresnel_equations.html) · [全反射与临界角](https://www.rp-photonics.com/total_internal_reflection.html)。进入和离开玻璃时，入射与出射介质的顺序也会交换。
- Khronos · GLSL 的 [reflect](https://registry.khronos.org/OpenGL-Refpages/gl4/html/reflect.xhtml) 和 [refract](https://registry.khronos.org/OpenGL-Refpages/gl4/html/refract.xhtml)。全反射时后者返回零向量。CPU 路径要在开平方前检查透射方向是否存在，过早截断负值会丢掉全反射判据。
- 项目 · [反射方向、透射判据和菲涅耳计算](src/main/java/dev/mcoo/irisaddon/optics/RayMath.java) · [玻璃出入口与裁切平面](src/main/java/dev/mcoo/irisaddon/BeamRefractionHelper.java) · [激光分支和预算](src/main/java/dev/mcoo/irisaddon/LaserOptics.java) · [跨介质的剩余射程](src/main/resources/assets/clair_de_mcoo/shaders/optics/attenuation.glsl)

### 色散和材料数据

- PBRT 4e · [光谱分布表示](https://pbr-book.org/4ed/Radiometry,_Spectra,_and_Color/Representing_Spectral_Distributions) · [从光谱到颜色](https://pbr-book.org/4ed/Radiometry,_Spectra,_and_Color/Color)。RP Photonics · [折射率](https://www.rp-photonics.com/refractive_index.html) · [色散](https://www.rp-photonics.com/chromatic_dispersion.html) · [阿贝数](https://www.rp-photonics.com/abbe_number.html) · [棱镜](https://www.rp-photonics.com/prisms.html)。
- Hale、Querry（1973），[Optical Constants of Water in the 200-nm to 200-μm Wavelength Region](https://doi.org/10.1364/AO.12.000555) · [水的光学常数表](https://refractiveindex.info/?shelf=main&book=H2O&page=Hale) · [空气折射率数据](https://refractiveindex.info/?shelf=other&book=air&page=Ciddor)。项目的空气、水和普通玻璃使用简化的折射率参数。材料实测表用于比较波长依赖，不能据此把游戏棱镜当作标定光谱仪。
- 对照 · [高斯光束](https://www.rp-photonics.com/gaussian_beams.html)和[激光束发散](https://www.rp-photonics.com/laser_beams.html)说明真实光束宽度随传播距离的变化。游戏中的可见光柱、路径宽度和能量截断由渲染参数控制。

## 材质、金属反射与镜面

LabPBR 把不同类型的材质信息放在同一张纹理的不同通道中。排查金属偏色时，先确认材质编码，再检查法线、视角和入射光颜色。把金属编号当成连续反射率读取，结果会完全不同。

- [shaderLABS · LabPBR Material Standard](https://shaderlabs.org/wiki/LabPBR_Material_Standard) · 法线、平滑度、介电材料反射率和预定义金属编号。对应 [材质读取](src/main/java/dev/mcoo/irisaddon/LabMaterials.java)、[230–237 号金属的近似线性 RGB 反射率与 Schlick 近似](src/main/java/dev/mcoo/irisaddon/PbrOptics.java)。
- Schlick（1994），[An Inexpensive BRDF Model for Physically-Based Rendering](https://doi.org/10.1111/1467-8659.1330233)。用法向入射反射率近似不同视角下的变化。
- Cook、Torrance（1982），[A Reflectance Model for Computer Graphics](https://doi.org/10.1145/357290.357293) · PBRT 4e 的[微表面粗糙度](https://pbr-book.org/4ed/Reflection_Models/Roughness_Using_Microfacet_Theory)与[导体反射模型](https://pbr-book.org/4ed/Reflection_Models/Conductor_BRDF)。Walter 等（2007），[Microfacet Models for Refraction through Rough Surfaces](https://www.cs.cornell.edu/~srm/publications/EGSR07-btdf.pdf)。这组文献用于比较微表面模型和项目中的粗糙度近似。
- McGuire、Mara（2014），[Efficient GPU Screen-Space Ray Tracing](https://jcgt.org/published/0003/04/04/paper.pdf)。对照屏幕空间方法的可见性边界。镜中可能出现主视野以外的灯，因此直射光和镜面光路要分别筛选。
- 项目 · [镜面分块掩码](src/main/java/dev/mcoo/irisaddon/MirrorTiles.java) · [光束与视锥](src/main/java/dev/mcoo/irisaddon/BeamFrustum.java) · [分块灯光排序](src/main/java/dev/mcoo/irisaddon/LightRounds.java) · [接收面着色](src/main/resources/assets/clair_de_mcoo/shaders/optics/receiver.glsl) · [次级光斑](src/main/resources/assets/clair_de_mcoo/shaders/optics/surface.fsh)

## 光照与空气散射

Clair 的射灯着色参考了表面反射模型和雾中回散射研究。定曝光照片用于对照热点、墙面和人物的亮度差异，不能直接换算成游戏中的照度。

- [Clair de Mcoo 的射灯颜色说明](https://github.com/RSEGordon/Clair-de-Mcoo/blob/v6.0.4/docs/spotlight-color.md)
- Pharr、Jakob、Humphreys，《Physically Based Rendering》第四版 · [Surface Reflection](https://pbr-book.org/4ed/Radiometry,_Spectra,_and_Color/Surface_Reflection)
- [FHWA 夜间能见度研究](https://www.fhwa.dot.gov/publications/research/safety/humanfac/04140/effect.cfm) · [ETC Stage Lighting Design：Color](https://blog.etcconnect.com/stage-lighting-design-part-6)
- Acebeam E75 实拍 · [Tim McMahon 的公园定曝光实拍](https://timmcmahon.com.au/posts/acebeam-e75/) · [Stephen Knight 的树林与聚光人像](https://www.stephenknightphotography.com/post/flashlight-review-acebeam-e75-5000k-90cri)

### 体积光沿视线的积分

- Kajiya、Von Herzen（1984），[Ray Tracing Volume Densities](https://doi.org/10.1145/800031.808594)。Max（1995），[Optical Models for Direct Volume Rendering](https://doi.org/10.1109/2945.468400)。从视线与介质的交段出发，分别考虑沿途的衰减与进入观察方向的散射光。
- PBRT 4e · [吸收、发射与散射](https://pbr-book.org/4ed/Volume_Scattering/Volume_Scattering_Processes) · [透射率](https://pbr-book.org/4ed/Volume_Scattering/Transmittance) · [相函数](https://pbr-book.org/4ed/Volume_Scattering/Phase_Functions) · [介质表示](https://pbr-book.org/4ed/Volume_Scattering/Media) · [体积散射积分器](https://pbr-book.org/4ed/Light_Transport_II_Volume_Rendering/Volume_Scattering_Integrators)。Henyey、Greenstein（1941），[Diffuse Radiation in the Galaxy](https://doi.org/10.1086/144246)，提供方向性散射的经典对照。
- RP Photonics · [Beer–Lambert 定律](https://www.rp-photonics.com/beer_lambert_law.html) · [吸收系数](https://www.rp-photonics.com/absorption_coefficient.html)。有色介质的路径长度会影响透过率。项目的染色玻璃与水使用游戏材质参数。
- GPU Gems · [Volume Rendering Techniques](https://developer.nvidia.com/gpugems/gpugems/part-vi-beyond-triangles/chapter-39-volume-rendering-techniques) · [Rendering Water Caustics](https://developer.nvidia.com/gpugems/gpugems/part-i-natural-effects/chapter-2-rendering-water-caustics)。对照 GPU Gems 3 的 [Volumetric Light Scattering as a Post-Process](https://developer.nvidia.com/gpugems/gpugems3/part-ii-light-and-shadows/chapter-13-volumetric-light-scattering-post-process)，可比较屏幕径向模糊与沿视线求交后积分的差别。
- 项目 · [光锥交段、可见性和水下路径](src/main/resources/assets/clair_de_mcoo/shaders/beam/volume.fsh) · [水面覆盖采样](src/main/java/dev/mcoo/irisaddon/vector/WaterPlaneSamples.java) · [面光源穿过水面](src/main/resources/assets/clair_de_mcoo/shaders/editor/water.glsl) · [随世界坐标变化的水下亮纹](src/main/resources/assets/clair_de_mcoo/shaders/optics/water.glsl) · [水下光柱实测说明](docs/release-6.0.3.md)

## 深度、重建和后处理

### 深度纹理与边缘

- Reed，[Visualizing Depth Precision](https://developer.nvidia.com/blog/visualizing-depth-precision/) · Khronos，[glDepthFunc](https://registry.khronos.org/OpenGL-Refpages/gl4/html/glDepthFunc.xhtml)。深度缓冲中的数值依赖投影和深度测试约定。比较遮挡距离前应先统一坐标空间。
- Williams（1983），[Pyramidal Parametrics](https://doi.org/10.1145/800059.801126) · PBRT 4e，[纹理过滤与层级选择](https://pbr-book.org/4ed/Textures_and_Materials/Image_Texture)。GLSL 的 [texelFetch](https://registry.khronos.org/OpenGL-Refpages/gl4/html/texelFetch.xhtml)、[textureLod](https://registry.khronos.org/OpenGL-Refpages/gl4/html/textureLod.xhtml) 和 [屏幕空间偏导](https://registry.khronos.org/OpenGL-Refpages/gl4/html/dFdx.xhtml)说明取单个像素、显式选层和估计局部变化的区别。
- Mitchell、Netravali（1988），[Reconstruction Filters in Computer Graphics](https://doi.org/10.1145/54852.378514)。Unser（1999），[Splines: A Perfect Fit for Signal and Image Processing](https://doi.org/10.1109/79.799930)。Sigg、Hadwiger，[Fast Third-Order Texture Filtering](https://developer.nvidia.com/gpugems/gpugems2/part-iii-high-quality-rendering/chapter-20-fast-third-order-texture-filtering)。这些资料可用于理解遮挡图重建时平滑与保边之间的取舍。
- 项目 · [半幅深度展开](src/main/java/dev/mcoo/irisaddon/PackedDepth.java) · [光束场景深度](src/main/java/dev/mcoo/irisaddon/BeamSceneDepth.java) · [深度引导合成](src/main/resources/assets/clair_de_mcoo/shaders/optics/composite.fsh) · [玻璃过渡和采样修复](docs/release-6.0.2.md)

### 光晕、星芒与 HDR

- Spencer 等（1995），[Physically-Based Glare Effects for Digital Images](https://doi.org/10.1145/218380.218466)。Hullin 等（2011），[Physically-Based Real-Time Lens Flare Rendering](https://doi.org/10.1145/2010324.1965003)。眩光、光圈衍射和镜片间的多次反射有不同成因。项目使用发光掩码、分级模糊与方向性星芒近似这些外观。
- GPU Gems · [Real-Time Glow](https://developer.nvidia.com/gpugems/gpugems/part-iv-image-processing/chapter-21-real-time-glow) · [Incremental Computation of the Gaussian](https://developer.nvidia.com/gpugems/gpugems3/part-vi-gpu-computing/chapter-40-incremental-computation-gaussian) · [LearnOpenGL 的 HDR Bloom 示例](https://learnopengl.com/Advanced-Lighting/Bloom)。用于对照亮部提取、分离卷积、不同尺度的光晕合成。
- Reinhard 等（2002），[Photographic Tone Reproduction for Digital Images](https://doi.org/10.1145/566570.566575)。Durand、Dorsey（2002），[Fast Bilateral Filtering for the Display of High-Dynamic-Range Images](https://doi.org/10.1145/566570.566574)。两篇论文讨论高动态范围图像如何呈现在显示设备上，适合对照场景线性输出和屏幕预览。
- 项目 · [发光掩码](src/main/java/dev/mcoo/irisaddon/EmissionMaskRenderer.java) · [单方向模糊](src/main/resources/assets/clair_de_mcoo/shaders/bloom/blur.fsh) · [三级合成](src/main/resources/assets/clair_de_mcoo/shaders/bloom/composite.fsh) · [后处理顺序](src/main/java/dev/mcoo/irisaddon/IrisBloomRenderer.java) · [回放光照层](src/main/java/dev/mcoo/irisaddon/EditorRadiance.java) · [摄影光照采集](src/main/java/dev/mcoo/irisaddon/HdrLightCapture.java)

## Iris 渲染管线与图形接口

以下是开发时查阅的开源项目。Clair 的渲染顺序和摄影接口见[渲染管线](docs/render-pipeline.md)与 [HDR 摄影 API v2](docs/hdr-photography-v2.md)。

- [BlockOfSky](https://github.com/hotpad100c/BlockOfSky) · 颜色缓冲与阴影深度访问见 [IrisAccess.java](https://github.com/hotpad100c/BlockOfSky/blob/main/src/client/java/ml/mypals/sky/client/iris/IrisAccess.java)。渲染阶段与着色器转换见 [IrisRenderingPipelineMixin.java](https://github.com/hotpad100c/BlockOfSky/blob/main/src/client/java/ml/mypals/sky/mixin/client/iris/IrisRenderingPipelineMixin.java) 和 [CommonTransformerMixin.java](https://github.com/hotpad100c/BlockOfSky/blob/main/src/client/java/ml/mypals/sky/mixin/client/iris/CommonTransformerMixin.java)。离屏纹理与深度复制见 [ShaderSkyHoles.java](https://github.com/hotpad100c/BlockOfSky/blob/main/src/client/java/ml/mypals/sky/client/ShaderSkyHoles.java) 和 [SkyPipelines.java](https://github.com/hotpad100c/BlockOfSky/blob/main/src/client/java/ml/mypals/sky/client/SkyPipelines.java)。
- [Ryan’s Rendering Kit](https://github.com/hotpad100c/ryansrenderingkit) · 自定义渲染管线与缓冲区管理见 [RyansRenderingKitRenderTypes.java](https://github.com/hotpad100c/ryansrenderingkit/blob/MultiVersion/src/main/java/ml/mypals/ryansrenderingkit/render/renderTypes/RyansRenderingKitRenderTypes.java) 和 [PipelineBufferedDrawer.java](https://github.com/hotpad100c/ryansrenderingkit/blob/MultiVersion/src/main/java/ml/mypals/ryansrenderingkit/era/pipeline/PipelineBufferedDrawer.java)。
- [Selective Rendering](https://github.com/hotpad100c/selective-rendering) · 实体绘制指令、顶点颜色与透明度处理见[架构说明](https://github.com/hotpad100c/selective-rendering/blob/main/docs/architecture.md)。

### 缓冲区约定与联动验证

- Iris Docs · [gbuffers](https://shaders.properties/current/reference/programs/gbuffers/) · [composite](https://shaders.properties/current/reference/programs/composite/) · [final](https://shaders.properties/current/reference/programs/final/)。光影包在不同阶段可能已经合成天空、水面和显示曲线，读取时机决定了还能保留哪些数据。
- Iris Docs · [depthtex](https://shaders.properties/current/reference/buffers/depthtex/) · [colortex](https://shaders.properties/current/reference/buffers/colortex/) · [shadowtex](https://shaders.properties/current/reference/buffers/shadowtex/) · [投影与视图矩阵](https://shaders.properties/current/reference/uniforms/matrices/) · [缓冲区格式](https://shaders.properties/current/reference/constants/buffer_format/)。同一个颜色附件编号在不同光影包里可能有不同含义。
- Khronos · [帧缓冲附件](https://registry.khronos.org/OpenGL-Refpages/gl4/html/glFramebufferTexture.xhtml) · [颜色与深度复制](https://registry.khronos.org/OpenGL-Refpages/gl4/html/glBlitFramebuffer.xhtml) · [混合因子](https://registry.khronos.org/OpenGL-Refpages/gl4/html/glBlendFunc.xhtml)。对应 [渲染目标](src/main/java/dev/mcoo/irisaddon/IrisRenderTargets.java)、[阶段接入](src/main/java/dev/mcoo/irisaddon/IrisStageHooks.java)和 [最终合成](src/main/java/dev/mcoo/irisaddon/FinalPassPipeline.java)。
- 项目 · [Flashback 与 Vector3 的布光设置](docs/vector3.md) · [旧版摄影接口](docs/hdr-photography-v1.md) · [分层取光示例](docs/examples/ClairPhotoBridgeV2.java) · [回放着色器检查](src/microCheck/java/dev/mcoo/irisaddon/vector/EditorShaderChecks.java) · [兼容性检查](src/microCheck/java/dev/mcoo/irisaddon/CompatibilityChecks.java)
- 适配对象 · [Iris](https://modrinth.com/mod/iris) · [Sodium](https://modrinth.com/mod/sodium) · [Flashback 0.43.6 for 26.2](https://modrinth.com/mod/flashback/version/Um7qd3Na) · [Voxy](https://modrinth.com/mod/voxy)。回放布光的接管开关和远景区块的灯光采集分别见 [EditorLights](src/main/java/dev/mcoo/irisaddon/vector/EditorLights.java) 与 [VoxyLights](src/main/java/dev/mcoo/irisaddon/VoxyLights.java)。

### 更新与性能核对

- 早期阶段测试 · [Iris 1.11.2 接入探测](docs/phase0-iris-1.11.2-probe.md) · [深度采样](docs/phase1-verification.md) · [体积光锥](docs/phase2-verification.md) · [多级 HDR Bloom](docs/phase3-verification.md)。这些记录描述对应阶段的环境，当前版本的行为以各版本修复说明为准。
- 光源范围与渲染预算 · [世界光源记录](docs/world-lights-4.0.3.md) · [方块光源扫描](src/main/java/dev/mcoo/irisaddon/WorldLightBlockScanner.java) · [发光体方向阴影图](src/main/java/dev/mcoo/irisaddon/EmitterVisibility.java) · [烟花预算](src/main/java/dev/mcoo/irisaddon/SparkBudget.java) · [渲染阶段计时](src/main/java/dev/mcoo/irisaddon/PassTimings.java)。复测远灯时应同时检查背后照入画面的光束和只出现在镜面里的灯。

## 延伸阅读

这些论文讨论稀疏体素存储、多光源筛选和体积光采样。此处列出可供比较的方法，具体实现和性能数据以 Clair 的版本说明及测试记录为准。

- Samuli Laine、Tero Karras（2010），[Efficient Sparse Voxel Octrees](https://research.nvidia.com/publication/2010-02_efficient-sparse-voxel-octrees)，I3D，55–63。[DOI](https://doi.org/10.1145/1730804.1730814)
- Ken Museth（2021），[NanoVDB: A GPU-Friendly and Portable VDB Data Structure for Real-Time Rendering and Simulation](https://research.nvidia.com/labs/prl/publication/nanovdb/)，SIGGRAPH Talks。[DOI](https://doi.org/10.1145/3450623.3464653)
- O. Olsson、M. Billeter、U. Assarsson（2012），[Clustered Deferred and Forward Shading](https://www.cse.chalmers.se/~uffe/clustered_shading_preprint.pdf)，High Performance Graphics，87–96。[DOI](https://doi.org/10.2312/EGGH/HPG12/087-096)
- T. Engelhardt、C. Dachsbacher（2010），[Epipolar Sampling for Shadows and Crepuscular Rays in Participating Media with Single Scattering](https://doi.org/10.1145/1730804.1730823)，I3D，119–125。
