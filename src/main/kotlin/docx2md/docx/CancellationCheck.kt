package docx2md.docx

/**
 * 取消信号（[docs/06](06-event-stream.md) §5.5）。
 *
 * 以参数传入而非实例字段，保证可重入：同一次 [DocxProjector.project] 调用内的检查点
 * 只使用本次传入的信号，多个投影并发/嵌套时互不干扰。
 *
 * 实现方通常抛 `CancellationException`；库**原样传播**，不包装为 [DocumentException]，
 * 也不转成返回值——协程取消依赖该异常穿透调用栈。
 */
fun interface CancellationCheck {
    fun check()

    companion object {
        /** 不取消。 */
        val None = CancellationCheck { }
    }
}
