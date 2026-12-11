scoreboard objectives add airport.papi dummy
scoreboard players set #c10 airport.papi 10
scoreboard players set #c100 airport.papi 100
scoreboard players set #c1000 airport.papi 1000
scoreboard players set #c9 airport.papi 9
scoreboard players set #c11 airport.papi 11
scoreboard players set #cn1 airport.papi -1
scoreboard players set #k62 airport.papi 1180
scoreboard players set #k46 airport.papi 647
scoreboard players set #k14 airport.papi 60
scoreboard players set #k02 airport.papi 1
scoreboard players set #pt airport.papi 0

# 跑道警戒灯的交替闪计数器（guard_blink）
scoreboard objectives add airport.guard dummy
scoreboard players set #gb airport.guard 0

# 障碍灯慢闪计数器（obstruction_blink，2s 一周期 = 30 闪/分钟）
scoreboard objectives add airport.obstruction dummy
scoreboard players set #ob airport.obstruction 0

# 黄闪警示灯常闪计数器（warning_blink，1s 一周期 = 4 拍 × 5 tick）
scoreboard objectives add airport.warn dummy
scoreboard players set #wb airport.warn 0

# 道口信号灯：左右检测结果 #cx（0 待机 / 1 有车）+ 交替闪节拍 #cb（0..3）；灯罩上记各自的机场状态
scoreboard players set #cx airport.warn 0
scoreboard players set #cb airport.warn 0

# A型区段信号机 / B型区段信号机状态（0 = 绿，1 = 红，2 = 黄）；#rs = 附近探测铁轨（0 无 / 1 有铁轨没车 / 2 有车）
scoreboard objectives add airport.block dummy
scoreboard players set #bs airport.block 0
scoreboard players set #es airport.block 0
scoreboard players set #rs airport.block 0

# 机动车信号灯三色循环计数器（vehicle_signal_cycle，18s 一周期）
scoreboard objectives add airport.signal dummy
scoreboard players set #vs airport.signal 0
scoreboard players set #vt airport.signal 0
scoreboard players set #c4 airport.signal 4

# 客户端面板动作通道（HiOre 面板 → /trigger airport.ui set N → tick 轮询）
scoreboard objectives add airport.ui trigger

# 探照灯张角/射程共享通道（D61）：面板 → /trigger airport.range|airport.fov → 写进交互箱 CustomName
scoreboard objectives add airport.range trigger
scoreboard objectives add airport.fov trigger

# 探照灯光束亮度共享通道（D63）：面板 → /trigger airport.beamlight → 写进亮度总线（百分比 10..150）
scoreboard objectives add airport.beamlight trigger

# 客户端「灯光参数复制器」粘贴通道（D65）：绝对朝向 1..16（0..15 档 +1）、绝对电源 1=开 / 2=关
scoreboard objectives add airport.dir trigger
scoreboard objectives add airport.power trigger
