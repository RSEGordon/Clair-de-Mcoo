# 宏：把 "mcoo_beam <射程> <张角>" 写进共享总线（0 尺寸数据交互箱）的 CustomName
# 注意必须写成**文本组件** {text:"..."}：写成字符串 '{"text":...}' 会被原版当字面文本（客户端 getString()
# 拿到带大括号的 JSON、前缀匹配失败；Jade 也会显示一整串 JSON）
# 客户端 mcoo_lights ≥ 26.12.18 读它；纯原版客户端完全看不到（数据交互箱不渲染、也没有碰撞盒）
# 宏函数每行都必须带 $(变量)，否则原版拒绝加载（No variables in macro）
$data modify entity @e[type=minecraft:interaction,tag=airport_search_bus,distance=..0.05,limit=1] CustomName set value {text:"mcoo_beam $(range) $(fov)"}
