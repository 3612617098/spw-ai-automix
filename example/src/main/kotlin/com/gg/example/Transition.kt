package com.codex.aimix
import com.sun.jna.Pointer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.*

class Transition(val rate:Int,val tail:FloatArray,val head:FloatArray,val length:Int) {
    val pcm=FloatArray(length*2)
    val handover:Int
    init {
        require(length>0 && pcm.size<=tail.size && pcm.size<=head.size)
        val base=tail.size-pcm.size
        val a=levels(tail,rate)
        val b=levels(head,rate)
        val step=rate/20
        val delay=(onset(b)*step).coerceAtMost(length/3)
        val trailing=(decay(a)*step).coerceAtMost(length/2)
        val end=(length-max(trailing,minOf(rate*3/2,length/3))).coerceAtLeast(2)
        val from=minOf(delay,end/2)
        val first=(end+rate/10+step-1)/step
        val last=minOf(first+18,(length-rate/5)/step,b.lastIndex)
        handover=((first..last).minByOrNull { b[it]+0.2*(it-first) }?.let{it*step+step/2}
            ?: (length-minOf(rate*1.25,length*0.28).toInt())).coerceIn(end,length)
        for(f in 0 until length){
            val angle=((f-from).toDouble()/max(1,end-1-from)).coerceIn(0.0,1.0)*PI/2
            val ga=cos(angle)
            val gb=sin(angle)
            val i=2*f
            val l=ga*tail[base+i]+gb*head[i]
            val r=ga*tail[base+i+1]+gb*head[i+1]
            val scale=1.0/max(1.0,max(abs(l),abs(r)))
            pcm[i]=(l*scale).toFloat()
            pcm[i+1]=(r*scale).toFloat()
        }
    }
    fun callback(first:()->Long, valid:()->Boolean, progress:AtomicInteger):Mixer.DSP =
        object:Mixer.DSP{
            var cursor=Long.MIN_VALUE
            override fun invoke(id:Int,channel:Int,data:Pointer,bytes:Int,user:Pointer?){
                if(!valid() || bytes<=0 || bytes%8!=0)return
                if(cursor==Long.MIN_VALUE)cursor=first()-bytes/8
                val n=bytes/8
                val skip=(-cursor).coerceIn(0L,n.toLong()).toInt()
                val src=cursor.coerceAtLeast(0L).coerceAtMost(length.toLong()).toInt()
                val frames=minOf(n-skip,length-src)
                if(frames>0){
                    data.write(skip*8L,pcm,src*2,frames*2)
                    progress.lazySet((src+frames)*2)
                }
                cursor+=n
            }
        }
    companion object{
        fun levels(x:FloatArray,rate:Int):List<Double>{
            val step=rate/10
            return List(x.size/step){ k ->
                var power=0.0
                for(i in k*step until (k+1)*step) power+=x[i]*x[i]
                10*log10(max(1e-12,power/step))
            }
        }
        private fun onset(b:List<Double>):Int {
            val floor=max(-65.0,b.sorted()[(b.size*.65).toInt()]-28)
            return (0..min(90,b.size-4)).firstOrNull { k-> b[k]>floor && (k..k+3).count { b[it]>floor }>=3 } ?: 0
        }
        private fun decay(a:List<Double>):Int {
            val floor=max(-58.0,a.sorted()[(a.size*.8).toInt()]-12)
            return (a.size-1-(a.indices.lastOrNull { a[it]>floor } ?: a.lastIndex)).coerceAtMost(180)
        }
        fun natural(tail:FloatArray,head:FloatArray,rate:Int):Double {
            val quiet=decay(levels(tail,rate))
            val enter=onset(levels(head,rate))
            return minOf(5.5+0.05*(quiet+enter),min(tail.size,head.size)/(2.0*rate))
        }
    }
}

