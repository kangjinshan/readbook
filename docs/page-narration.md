# 随页原声朗读

Android TV 1.2.0 支持进入页面自动朗读、前后翻页切换录音位置，以及当前画面结束后停止。双页按原书顺序先左后右；设置中可关闭自动朗读或重播本页，播放/暂停媒体键也可控制。按确认键进入选词或点击查词时立即暂停原声，退出选词与释义浮窗后从暂停位置继续；离开阅读器立即停止。

## 时间轴与页面

原始 MP3 保持不变。离线处理使用逐词识别的时间戳，将录音与 EPUB 原始文字节点对应，生成每章源词索引和插图的时间段。大写首字母拆成多个 span、隐藏的放大面板、扫描转换文本的连写词都需要保留与客户端一致的词索引。图片中的手写便条可通过 OCR 和人工核对补入时间段。

客户端在实际排版后提取当前可见文字/图片的索引，选择对应的录音区间。字号、双页重排和翻页改变不要求重新切割 MP3。固定跨页使用整个出版画布的文字，分成独立 spine 页的书仍按各自章节索引查找时间轴。章节 HTML 的 SHA-256 必须匹配，否则该章不播放旧时间轴。

没有对应录音的封面、附录或其他内容保持静音。导入报告应分别核对正文与片头/附录，不能只凭整本识别匹配率判定正文是否完整。

## 服务与播放器

- `GET /api/tv/books/:bookId/narration` 返回可用状态与时间轴；旧服务没有该接口时，客户端正常阅读。
- `GET /api/tv/books/:bookId/narration/audio/:digest` 提供录音及字节区间请求，验证设备、有效绑定、当前儿童授权和书籍归属。
- `/storage/narration` 不提供直接静态访问；路径编码和重复斜线不能绕过验证。
- 录音仅从同源的固定 API 路径下载，不跟随重定向；SHA-256 验证后交给本地播放器。缓存按最近使用裁剪至约 96MB。
- `ReaderNarrationPlayer` 通过 `MediaExtractor + MediaCodec + AudioTrack` 精确裁剪本页录音区间，以小缓冲流式输出，并结合 `AudioTrack.getTimestamp()` 单调追踪真实发声进度，避免切页起播时缓冲校正导致的高亮回跳。每次播放由独立会话隔离，停止和释放不阻塞遥控输入。
- 自动朗读须等服务端允许当前书籍阅读后开始，并遵循原有防沉迷计时。查词和暂停朗读不会重置阅读时长。

## 随读同步高亮（Android TV 1.4.0）

- 朗读过程中实时显示「整句浅底 + 当前词深亮」暖色护眼跟读层，不改写页面正文 DOM，避免影响原书排版与查词选区；朗读中按确认进入查词时暂停原声，光标直接落在刚刚朗读完的单词（若属词组则自动选中完整词组），高亮同步切为对应句子的柔和暂停态，收起选词与释义后从停顿处无缝续读。
- `reader-narration.js` 结合英文常见缩写、跨段续句与栏边界划定句界，并按实际可见文本行高归一化高亮框，避免跨行或插图页遮挡；无逐词坐标的图片线索则以柔和光框提示当前插图。

## 离线生成与导入

`server/scripts/build_narration.py` 接受章 JSON、Azure Fast Transcription 的逐词结果和原 MP3：

```bash
python3 scripts/build_narration.py --book-id <id> \
  --chapters <parsed-chapters-directory> --transcript <word-timestamps.json> \
  --audio <original.mp3> --output <private-staging-directory>
```

章节目录可附 `image-transcripts.json`（资源路径到 OCR 文本）和 `image-narration-overrides.json`（经核对的音频开始毫秒到图片资源路径）。输出包括按录音哈希命名的 MP3、`manifest.json` 和对齐报告。所有录音、识别结果、时间轴和私有导入清单都不进入 Git。

导入先验证录音哈希、区间边界及所有章节源哈希，再发布录音文件和原子替换时间轴。原书文本、章节页码、授权、书签和阅读进度不受音频导入影响，后端无需数据库结构迁移。

## 验证

运行后端完整测试/构建和 TV 单元测试。对齐工具另执行：

```bash
python3 -m unittest discover -s scripts -p 'test_narration_alignment.py'
```

真机 `ReaderNarrationPlayerDeviceTest` 使用静音样本验证连续快速切页只播最终区间、区间结束停止、准备期间停止不会迟到播放，以及释放不阻塞调用线程。发布版另检查实际图书的进入、前后翻页、自动停止、查词恢复、朗读开关和离开页面停止。
