package net.ballmerlabs.uscatterbrain.network.meshtastic.utils

import androidx.room.concurrent.AtomicInt
import com.google.protobuf.MessageLite
import io.reactivex.Completable
import io.reactivex.Flowable
import io.reactivex.Maybe
import io.reactivex.processors.PublishProcessor
import net.ballmerlabs.scatterproto.ScatterSerializable
import net.ballmerlabs.uscatterbrain.util.scatterLog
import okio.withLock
import org.reactivestreams.Subscriber
import java.util.TreeMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.locks.ReentrantLock

class MeshtasticPacketStream<T: SeqLike<U>, U: MessageLite>(
    val parser: ScatterSerializable.Companion.Parser<U, T>
) : Flowable<T>() {
    private val log by scatterLog()
    private val currentSeq = AtomicInt(0)
    private val waiting = ConcurrentLinkedQueue<T>()
    private val lock = ReentrantLock()
    private var endSeq: Int? = null
    val buf = TreeMap<Int, T>()
    val obs = PublishProcessor.create<T>()

    fun close() {
        log.v("stream for ${parser.type} completed")
        obs.onComplete()
    }

    fun pushPacket(packet: T) {
        if (packet.seq == currentSeq.get()) {
            currentSeq.incrementAndGet()
            obs.onNext(packet)
        } else {
            buf[packet.seq] = packet
        }

        var seq = currentSeq.get()
        while (buf.containsKey(seq)) {
            val item = buf.remove(seq++)
            if (item != null) {
                obs.onNext(item)
            }
        }
        currentSeq.set(seq)
        if(packet.end)
            endSeq = packet.seq

        val end = endSeq
        if (end != null && currentSeq.get() > end)
            close()
    }

    fun onPacket(packet: T): Completable {
        lock.withLock {
            if (obs.hasSubscribers()) {
                pushPacket(packet)
            } else {
                waiting.add(packet)
            }

        }
        return Completable.complete()
    }

    override fun subscribeActual(observer: Subscriber<in T>?) {
        lock.withLock {
            if (observer != null) {
                obs.subscribe(observer)
                var t = waiting.poll()
                while (t != null) {
                    pushPacket(t)
                    t = waiting.poll()
                }
            }
        }
    }
}