package net.ballmerlabs.uscatterbrain.util
import android.util.Log
import io.reactivex.FlowableSubscriber
import io.reactivex.Maybe
import io.reactivex.Single
import org.reactivestreams.Subscription
import java.util.Queue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class QueueItem<T>(
    val item: T?
)

class QueueSubject<T>(): FlowableSubscriber<T> {
    val queue = LinkedBlockingQueue<QueueItem<T>>()
    val complete = AtomicBoolean(false)
    val lock = ReentrantLock()
    val subscription = mutableSetOf<Subscription>()
    override fun onSubscribe(s: Subscription) {
        lock.withLock {
            subscription.add(s)
            s.request(1)
        }
    }


    fun poll(): T? = lock.withLock {
        if (queue.peek()?.item == null)
            null
        else
            queue.poll()?.item
    }

    override fun onNext(t: T?) {
        lock.withLock {
            queue.offer(QueueItem(t))
            subscription.forEach { s -> s.request(1) }
        }
    }

    override fun onError(t: Throwable?) {
        lock.withLock {
            complete.set(true)
            queue.offer(QueueItem(null))
        }
    }

    fun hasItem(): Boolean {
        Log.v("debug","queue hasItem empty=${queue.isEmpty()} item=${queue.peek()?.item}")
        lock.withLock {
            return !(queue.isEmpty() || queue.peek()?.item == null)
        }
    }

    fun getOrNull(): Single<QueueItem<T>> {
        return Single.defer {
            lock.withLock {
                if (complete.get() && (queue.isEmpty() || queue.peek()?.item == null)) {
                    Single.just(QueueItem(null))
                } else {
                    val item = queue.poll()?.item
                    if (item != null)
                        Single.just(QueueItem(item))
                    else
                        Single.just(QueueItem(null))
                }
            }
        }
    }

    fun get(): Maybe<T> {
        return Maybe.defer {
            lock.withLock {
                if (complete.get() && (queue.isEmpty() || queue.peek()?.item == null)) {
                    Maybe.empty()
                } else {
                    val item = queue.poll()?.item
                    if (item != null)
                        Maybe.just(item)
                    else
                        Maybe.empty()
                }
            }
        }
    }

    override fun onComplete() {
        Log.e("debug", "queue complete?")
        lock.withLock {
            complete.set(true)
            queue.offer(QueueItem(null))
        }
    }
}