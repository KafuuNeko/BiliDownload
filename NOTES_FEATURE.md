# 生成图文笔记

登录后，在视频或番剧详情页点击某一集的笔记图标。确认后会下载字幕和临时视频，生成一份横版 A4 PDF。生成期间点进度圈中的关闭按钮可以取消。此操作不影响普通下载任务。

## 生成与导出

- 字幕优先使用简体中文，找不到时使用第一条可用字幕。没有字幕时结束生成。
- 优先选择不低于 720P 的最低清晰度，只有低清流时选择最高一档。同档优先 AVC、HEVC、AV1，再比较码率。使用接口返回的主备地址，复用普通下载的请求头、范围校验、分块恢复和重试上限。刷新地址时保持原视频规格。
- 每条字幕取中点截图，裁去顶部四分之一。相邻保留画面按 128 × 72 像素签名去重，变化像素占比超过 0.3% 才添加新图。图下标注字幕起止时间和取帧时间。
- 无法识别视频时结束生成。字幕结束时间与视频时长相差超过 5 秒、部分截图缺失或所有截图都失败时，先显示提示，由用户决定是否导出。主动去重不算缺帧。
- 保存时默认使用经清理的分集名。选择器打开后系统回收进程，返回时会继续导出。若系统已回收缓存，页面会提示重新生成。放弃导出或写入完成后删除本次缓存 PDF。

## 实现与验证

- [NotesExport.kt](app/src/main/java/cc/kafuu/bilidownload/common/notes/NotesExport.kt) 为每次操作分配独立缓存标识，生成结束时清理工作目录，后续生成时清理超过七天的遗留缓存。
- [NotesPdfGenerator.kt](app/src/main/java/cc/kafuu/bilidownload/common/notes/NotesPdfGenerator.kt) 用 FFmpegKit 逐条抽帧，每次只保留当前截图和上一张的签名。
- [NotesPdfWriter.kt](app/src/main/java/cc/kafuu/bilidownload/common/notes/NotesPdfWriter.kt) 复用一张双倍分辨率的页面位图，逐页写入 JPEG 和检索文字层。页面外观由 Android 绘制，文字提取效果取决于阅读器和字符支持。
- [NotesPdfGeneratorTest.kt](app/src/androidTest/java/cc/kafuu/bilidownload/NotesPdfGeneratorTest.kt) 在设备上检查有效视频、无效输入、重复画面、缺帧、取消及首尾页渲染。向仪器测试传入 `-e notesCount 1200` 可运行一小时合成样本。每条字幕仍须单独定位和解码，处理时间随视频和设备而异。

## 本地验证

在项目根目录执行 `./gradlew :app:assembleDebug :app:assembleDebugAndroidTest` 构建调试包和仪器测试包。设备上的覆盖升级需要新旧包使用相同签名。
