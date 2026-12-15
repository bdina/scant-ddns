package concurrent

import java.util.concurrent.{Executor, ExecutorService, SynchronousQueue, ThreadFactory, ThreadPoolExecutor, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.ExecutionContext

object BlockingExecutionContext extends app.ScantLogging {
  private final val ThreadStackBytes: Long = 262144L
  private final val MaxThreads: Int = 4
  private final val KeepAliveSeconds: Long = 30L

  private val threadCounter = new AtomicInteger(1)
  private val threadFactory = new ThreadFactory {
    override def newThread(runnable: Runnable): Thread = {
      val threadName = s"scant-blocking-io-${threadCounter.getAndIncrement()}"
      val thread = new Thread(null, runnable, threadName, ThreadStackBytes)
      thread.setDaemon(true)
      thread
    }
  }

  private val service: ExecutorService = new ThreadPoolExecutor(
    0
  , MaxThreads
  , KeepAliveSeconds
  , TimeUnit.SECONDS
  , new SynchronousQueue[Runnable]()
  , threadFactory
  , new ThreadPoolExecutor.CallerRunsPolicy()
  )

  val executor: Executor = service
  val executionContext: ExecutionContext = ExecutionContext.fromExecutorService(service)

  def shutdown(): Unit = {
    service.shutdown()
    logger.info("blocking execution context shutdown")
  }
}
