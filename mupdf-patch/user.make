# macOS/desktop Java build: slim embedded fonts.
# 保留基本中文(约 14-15MB):用下面两行
tofu = yes
tofu_cjk_lang = yes
# 不要内嵌中文(约 10-11MB):注释掉上面 tofu_cjk_lang,改成下面这行
#tofu_cjk = yes

# 关掉连字符表,省约 0.6MB
CFLAGS += -DFZ_ENABLE_HYPHEN=0
# 库内符号默认隐藏,配合最终链接的 -dead_strip 才能回收未用代码
CFLAGS += -fvisibility=hidden
