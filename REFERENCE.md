# Clair de Mcoo · 光照与渲染参考文献

## 光束遮挡与体素遍历

Clair 逐格检查光路上的方块、染色玻璃和水面。从 6.0.5 起，射线遇到整段空气时可以直接跳到下一个区块段边界。下列两篇论文分别介绍逐格遍历和分层跳过空区域的原理。

- John Amanatides、Andrew Woo（1987），[A Fast Voxel Traversal Algorithm for Ray Tracing](https://diglib.eg.org/items/60c72224-00f3-416d-9952-ee41e8c408da)，Eurographics。[DOI](https://doi.org/10.2312/egtp.19871000)
- Ken Museth（2014），[Hierarchical Digital Differential Analyzer for Efficient Ray-Marching in OpenVDB](https://www.museth.org/Ken/Publications_files/Museth_SIG14.pdf)，SIGGRAPH Talks。[DOI](https://doi.org/10.1145/2614106.2614136)
- 项目记录 · [6.0.5 光束遮挡与空区块段跨越](https://github.com/RSEGordon/Clair-de-Mcoo/blob/v6.0.5/docs/release-6.0.5.md) · [五档性能测试与画面对照](https://github.com/RSEGordon/Clair-de-Mcoo/blob/v6.0.5/docs/occlusion-performance-6.0.5-rc.3.md)

## 光照与空气散射

Clair 的射灯着色参考了表面反射模型和雾中回散射研究。定曝光照片用于对照热点、墙面和人物的亮度差异，不能直接换算成游戏中的照度。

- [Clair de Mcoo 的射灯颜色说明](https://github.com/RSEGordon/Clair-de-Mcoo/blob/v6.0.4/docs/spotlight-color.md)
- Pharr、Jakob、Humphreys，《Physically Based Rendering》第四版 · [Surface Reflection](https://pbr-book.org/4ed/Radiometry,_Spectra,_and_Color/Surface_Reflection)
- [FHWA 夜间能见度研究](https://www.fhwa.dot.gov/publications/research/safety/humanfac/04140/effect.cfm) · [ETC Stage Lighting Design：Color](https://blog.etcconnect.com/stage-lighting-design-part-6)
- Acebeam E75 实拍 · [Tim McMahon 的公园定曝光实拍](https://timmcmahon.com.au/posts/acebeam-e75/) · [Stephen Knight 的树林与聚光人像](https://www.stephenknightphotography.com/post/flashlight-review-acebeam-e75-5000k-90cri)

## Iris 渲染管线与图形接口

以下是开发时查阅的开源项目。Clair 的渲染顺序和摄影接口见[渲染管线](docs/render-pipeline.md)与 [HDR 摄影 API v2](docs/hdr-photography-v2.md)。

- [BlockOfSky](https://github.com/hotpad100c/BlockOfSky) · 颜色缓冲与阴影深度访问见 [IrisAccess.java](https://github.com/hotpad100c/BlockOfSky/blob/main/src/client/java/ml/mypals/sky/client/iris/IrisAccess.java)。渲染阶段与着色器转换见 [IrisRenderingPipelineMixin.java](https://github.com/hotpad100c/BlockOfSky/blob/main/src/client/java/ml/mypals/sky/mixin/client/iris/IrisRenderingPipelineMixin.java) 和 [CommonTransformerMixin.java](https://github.com/hotpad100c/BlockOfSky/blob/main/src/client/java/ml/mypals/sky/mixin/client/iris/CommonTransformerMixin.java)。离屏纹理与深度复制见 [ShaderSkyHoles.java](https://github.com/hotpad100c/BlockOfSky/blob/main/src/client/java/ml/mypals/sky/client/ShaderSkyHoles.java) 和 [SkyPipelines.java](https://github.com/hotpad100c/BlockOfSky/blob/main/src/client/java/ml/mypals/sky/client/SkyPipelines.java)。
- [Ryan’s Rendering Kit](https://github.com/hotpad100c/ryansrenderingkit) · 自定义渲染管线与缓冲区管理见 [RyansRenderingKitRenderTypes.java](https://github.com/hotpad100c/ryansrenderingkit/blob/MultiVersion/src/main/java/ml/mypals/ryansrenderingkit/render/renderTypes/RyansRenderingKitRenderTypes.java) 和 [PipelineBufferedDrawer.java](https://github.com/hotpad100c/ryansrenderingkit/blob/MultiVersion/src/main/java/ml/mypals/ryansrenderingkit/era/pipeline/PipelineBufferedDrawer.java)。
- [Selective Rendering](https://github.com/hotpad100c/selective-rendering) · 实体绘制指令、顶点颜色与透明度处理见[架构说明](https://github.com/hotpad100c/selective-rendering/blob/main/docs/architecture.md)。

## 延伸阅读

这些论文讨论稀疏体素存储、多光源筛选和体积光采样。此处列出可供比较的方法，具体实现和性能数据以 Clair 的版本说明及测试记录为准。

- Samuli Laine、Tero Karras（2010），[Efficient Sparse Voxel Octrees](https://research.nvidia.com/publication/2010-02_efficient-sparse-voxel-octrees)，I3D，55–63。[DOI](https://doi.org/10.1145/1730804.1730814)
- Ken Museth（2021），[NanoVDB: A GPU-Friendly and Portable VDB Data Structure for Real-Time Rendering and Simulation](https://research.nvidia.com/labs/prl/publication/nanovdb/)，SIGGRAPH Talks。[DOI](https://doi.org/10.1145/3450623.3464653)
- O. Olsson、M. Billeter、U. Assarsson（2012），[Clustered Deferred and Forward Shading](https://www.cse.chalmers.se/~uffe/clustered_shading_preprint.pdf)，High Performance Graphics，87–96。[DOI](https://doi.org/10.2312/EGGH/HPG12/087-096)
- T. Engelhardt、C. Dachsbacher（2010），[Epipolar Sampling for Shadows and Crepuscular Rays in Participating Media with Single Scattering](https://doi.org/10.1145/1730804.1730823)，I3D，119–125。
