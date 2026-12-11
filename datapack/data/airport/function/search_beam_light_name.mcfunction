# 宏：把 "mcoo_beam_light <百分比>" 写进亮度总线（0 尺寸数据交互箱）的 CustomName
# 必须写文本组件 {text:"..."}（字符串会被当字面文本）；宏函数每行都必须带 $(变量)
$data modify entity @e[type=minecraft:interaction,tag=airport_search_bus_light,distance=..0.05,limit=1] CustomName set value {text:"mcoo_beam_light $(percent)"}
