package com.ld.ktv

import com.ld.ktv.net.Async
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 业务线程池被慢任务挤满时，后续提交的业务任务也不能被丢弃。 */
class AsyncImageIsolation209Test {
    @Test
    fun burstBeyondQueueCapacityStillExecutesEveryTask() {
        val total = 90
        val done = CountDownLatch(total)
        val counter = AtomicInteger(0)
        repeat(total) {
            Async.run({
                Thread.sleep(60L)
                counter.incrementAndGet()
                done.countDown() // 在后台 work 完成点计数，直接验证任务不被线程池拒绝丢弃
            }) { _ -> }
        }
        assertTrue("压入 90 个任务后必须全部执行并回调完成，不能静默丢弃", done.await(20, TimeUnit.SECONDS))
        assertEquals(total, counter.get())
    }
}
