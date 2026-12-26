package com.codex.aimix
import com.sun.jna.*
import com.xuncorp.spw.workshop.api.*
import org.pf4j.Extension
import java.util.concurrent.*
import kotlin.math.*

@Extension
class ClockEvents: PlaybackExtensionPoint {
    override fun onPositionUpdated(position:Long) { Mixer.clock=position; Mixer.stamp=System.nanoTime(); Mixer.observe(position) }
    override fun onSeekTo(position:Long) { Mixer.clock=position; Mixer.stamp=System.nanoTime(); Mixer.serial++; Mixer.seekEvent(position) }
}

object Mixer {
    private data class Watch(val path:String,val target:Long,val start:Long,val retried:Boolean)
    @Volatile private var watch:Watch?=null
    fun deviation(target:Long,actual:Long,age:Long)=actual-target-age
    fun retryAllowed(delta:Long,age:Long,retried:Boolean)=!retried && age in 180L..2100L && abs(delta)>450
    fun seekEvent(ms:Long){
        val w=watch ?: return
        if(abs(ms-w.target)>120) watch=null
    }
    fun sendAligned(path:String,ms:Long,retried:Boolean){
        val api=WorkshopApi.playback
        if(api.getCurrentMediaItem()?.path!=path || !api.isPlaying())return
        watch=Watch(path,ms,System.nanoTime(),retried)
        api.seekTo(ms)
        Diagnostics.note("seek targetMs="+ms+" retry="+retried)
    }
    fun observe(ms:Long){
        val w=watch ?: return
        val age=(System.nanoTime()-w.start)/1000000L
        if(age<180)return
        pool?.execute {
            if(watch!==w)return@execute
            val api=WorkshopApi.playback
            if(age>2100 || !api.isPlaying() || api.getCurrentMediaItem()?.path!=w.path){
                watch=null
                Diagnostics.note("verification expired")
                return@execute
            }
            val delta=deviation(w.target,ms,age)
            Diagnostics.note("playback actualMs="+ms+" expectedMs="+(w.target+age)+" deltaMs="+delta)
            if(watch!==w)return@execute
            watch=null
            if(retryAllowed(delta,age,w.retried))sendAligned(w.path,w.target+age,true)
        }
    }
    @Volatile var clock=0L
    @Volatile var stamp=0L
    @Volatile var serial=0
    @Volatile var ready:String?=null
    @Volatile private var version=0
    private var pool:ScheduledExecutorService?=null
    interface DSP:Callback { fun invoke(id:Int,channel:Int,data:Pointer,bytes:Int,user:Pointer?) }
    interface Bass:Library {
        fun BASS_ChannelGetInfo(h:Int,i:BassRuntime.ChannelInfo):Boolean
        fun BASS_ChannelSetPosition(h:Int,pos:Long,mode:Int):Boolean
        fun BASS_ChannelIsActive(h:Int):Int
        fun BASS_ChannelGetLength(h:Int,mode:Int):Long
        fun BASS_ChannelGetPosition(h:Int,mode:Int):Long
        fun BASS_ChannelBytes2Seconds(h:Int,b:Long):Double
        fun BASS_ChannelSetDSP(h:Int,proc:DSP,user:Pointer?,priority:Int):Int
        fun BASS_ChannelRemoveDSP(h:Int,d:Int):Boolean
    }
    private val bass by lazy { Native.load("bass",Bass::class.java) }
    private var pending=0
    private var pendingPath:String?=null
    private var pendingOffset=0L
    private fun undoPrime(){
        val id=pending
        pending=0
        if(id!=0) runCatching {
            val info=BassRuntime.ChannelInfo()
            if(WorkshopApi.playback.getCurrentMediaItem()?.path!=pendingPath && bass.BASS_ChannelGetInfo(id,info) &&
                info.flags and Int.MIN_VALUE!=0 && info.filename?.getWideString(0)==pendingPath &&
                bass.BASS_ChannelGetPosition(id,0)==pendingOffset) bass.BASS_ChannelSetPosition(id,0,0)
        }
    }
    private var task:ScheduledFuture<*>?=null
    private var attached:Pair<Int,Int>?=null
    private var callback:DSP?=null
    @Synchronized fun reset(){
        undoPrime()
        version++
        ready=null
        task?.cancel(false)
        attached?.let { (h,d)-> bass.BASS_ChannelRemoveDSP(h,d) }
        attached=null
        callback=null
    }
    @Synchronized fun stop(){ watch=null; reset(); pool?.shutdownNow(); pool=null; stamp=0 }
    fun gains(t:Double):Double {
        val x=t.coerceIn(0.0,1.0)
        return x*x*(3-2*x)
    }
    fun blend(out:FloatArray,head:FloatArray,offset:Int,total:Int){
        for(i in out.indices){
            val k=offset+i
            if(k<0 || k>=head.size) continue
            val g=gains((k/2).toDouble()/total)
            out[i]=(out[i]*(1-g)+head[k]*g).toFloat().coerceIn(-1f,1f)
        }
    }
    private fun candidates():Set<Int>{
        val type=HostBridge.controllerType()
        val ctrl=type.getDeclaredField("INSTANCE").apply{isAccessible=true}.get(null)
        val service=type.getDeclaredField("service").apply{isAccessible=true}.get(ctrl) ?: return emptySet()
        val player=service.javaClass.methods.firstOrNull { it.parameterCount==0 && (it.name=="getPlayer" || it.returnType.name=="com.xuncorp.pisces.PiscesPlayer") }?.apply { trySetAccessible() }?.invoke(service) ?: return emptySet()
        val ids=mutableSetOf<Int>()
        val seen=java.util.IdentityHashMap<Any,Boolean>()
        fun visit(x:Any,depth:Int){
            if(depth>4 || seen.size>80 || seen.put(x,true)!=null)return
            for(f in generateSequence<Class<*>>(x.javaClass){it.superclass}.takeWhile { it!=Any::class.java }.flatMap { it.declaredFields.asSequence() }){
                if(java.lang.reflect.Modifier.isStatic(f.modifiers) || !f.trySetAccessible()) continue
                val v=f.get(x) ?: continue
                if(v is Map<*,*> && x.javaClass.name.contains("bass",true)) v.keys.filterIsInstance<Int>().filter { it!=0 }.forEach { ids.add(it) }
                else if(v is Int && v<0) ids.add(v)
                else if(v.javaClass.name.startsWith("com.xuncorp.pisces.") || v.javaClass.name.contains(".bass.impl.")) visit(v,depth+1)
            }
        }
        visit(player,0)
        return ids
    }
    fun prime(api:Bass,id:Int,path:String,rate:Int,seconds:Double):Boolean {
        val info=BassRuntime.ChannelInfo()
        if(!api.BASS_ChannelGetInfo(id,info) || info.freq!=rate || info.chans!=2 ||
            info.flags and 0x200100!=0x200100 || info.flags and Int.MIN_VALUE==0)return false
        if(api.BASS_ChannelIsActive(id)!=1 || api.BASS_ChannelGetPosition(id,0)!=0L)return false
        val name=info.filename?.getWideString(0) ?: return false
        if(!name.equals(path,true))return false
        val offset=(seconds*rate).roundToLong()*8
        if(offset<=0 || offset>=api.BASS_ChannelGetLength(id,0))return false
        return api.BASS_ChannelSetPosition(id,offset,0)
    }
    private fun position(h:Int)=bass.BASS_ChannelBytes2Seconds(h,bass.BASS_ChannelGetPosition(h,0))
    private fun strong(r:AnalysisReport)=r.downbeats.flatMap { it.asList() }.filter { t ->
        r.downbeats.count { seq -> seq.any { abs(it-t)<0.075 } }>=2
    }
    private fun List<FloatArray>.flattenTimes()=flatMap { it.asList() }
    fun plan(a:AnalysisReport,b:AnalysisReport):Double? {
        if(a.durationSeconds<16 || b.durationSeconds<12)return null
        val intro=strong(b).filter{it in 0f..3f}.minOrNull() ?: 0f
        return strong(a).map{it.toDouble()-intro}.filter{a.durationSeconds-it in 3.0..9.0}
            .minByOrNull{abs(a.durationSeconds-it-6)}
            ?: a.beats.flattenTimes().map { it.toDouble()-intro }.filter { a.durationSeconds-it in 3.5..7.5 }
                .minByOrNull { abs(a.durationSeconds-it-5) }
            ?: (a.durationSeconds-4.0)
    }
    fun handoffMs(duration:Double,origin:Double,pos:Double,written:Int,rate:Int):Long {
        val span=duration-origin
        val elapsed=pos-origin
        val mixed=written*0.5/rate
        val target=span-minOf(1.25,span*0.28)
        if(span<0.65 || elapsed<target || mixed<target-0.06 || !pos.isFinite())return -1L
        return (minOf(elapsed,mixed)*1000).toLong()
    }
    fun restartAt(planned:Double,position:Double)=maxOf(planned,position)
    @Synchronized fun arm(h:HostSnapshot,a:AnalysisReport,b:AnalysisReport){
        reset()
        val proposed=plan(a,b) ?: return
        if(b.durationSeconds<12 || h.nextPath==null || h.currentPath==null)return

        val token=version
        val executor=pool ?: Executors.newSingleThreadScheduledExecutor { Thread(it,"AI crossfade").apply{isDaemon=true} }.also{pool=it}
        val prepared=lazy {
            val rate=a.sampleRate
            val tail=BassRuntime.decode(h.currentPath,30,true)
            require(tail.channels==2)
            val head=BassRuntime.head(h.nextPath,rate,minOf(30,b.durationSeconds.toInt()-1))
            val natural=Transition.natural(tail.pcm,head,rate)
            val overlap=if(natural>5.8 || abs(a.durationSeconds-proposed-4.0)<0.0001) natural else a.durationSeconds-proposed
            val frames=(overlap*rate).roundToInt().coerceIn(1,minOf(tail.pcm.size,head.size)/2)
            val tailWindow=tail.pcm.copyOfRange(tail.pcm.size-frames*2,tail.pcm.size)
            val headWindow=head.copyOfRange(0,frames*2)
            Diagnostics.note("transition window seconds="+frames.toDouble()/rate+" source cap=30")
            Transition(rate,tailWindow,headWindow,frames)
        }
        var origin=0.0
        var probeAt=0L
        var reported=false
        var target=0.0
        var mixed=java.util.concurrent.atomic.AtomicInteger()
        var channel=0
        var seek=serial
        var settle=0L
        var previous=0.0
        var checkAt=0L
        fun relocate(){
            synchronized(this){
                if(version!=token)return
                ready=null
                undoPrime()
                seek=serial
                attached?.let { (c,d)-> bass.BASS_ChannelRemoveDSP(c,d) }
                attached=null
                callback=null
                channel=0
                previous=0.0
                checkAt=0L
                settle=System.nanoTime()+90000000L
                Diagnostics.note("seek reuse edges serial="+seek)
            }
        }
        task=executor.scheduleWithFixedDelay({
            if(version!=token)return@scheduleWithFixedDelay
            try {
                val api=WorkshopApi.playback
                if(api.getCurrentMediaItem()?.path!=h.currentPath) error("changed")
                if(serial!=seek) relocate()
                if(System.nanoTime()<settle)return@scheduleWithFixedDelay
                if(!api.isPlaying()) return@scheduleWithFixedDelay
                val now=System.nanoTime()
                if(now>=checkAt){
                    if(HostBridge.capture()!=h)error("queue")
                    checkAt=now+200000000
                }
                if(channel==0){
                    if(now+190000000<checkAt) return@scheduleWithFixedDelay
                    if(now-stamp !in 0L..1800000000L || clock<1000){ Diagnostics.note("waiting for playback clock"); return@scheduleWithFixedDelay }
                    val ids=candidates()
                    val id=ids.firstOrNull { c ->
                        val i=BassRuntime.ChannelInfo()
                        bass.BASS_ChannelGetInfo(c,i) && i.chans==2 && i.freq==a.sampleRate && i.flags and 256!=0 &&
                        abs(bass.BASS_ChannelBytes2Seconds(c,bass.BASS_ChannelGetLength(c,0))-a.durationSeconds)<0.12 &&
                        abs(position(c)-clock/1000.0)<2.0
                    } ?: run { Diagnostics.note("no matching float stereo channel candidates="+ids.size); return@scheduleWithFixedDelay }
                    val rate=a.sampleRate
                    val full=prepared.value
                    val start=a.durationSeconds-full.length.toDouble()/rate
                    origin=restartAt(start,position(id))
                    reported=false
                    val epoch=seek
                    val progress=java.util.concurrent.atomic.AtomicInteger()
                    mixed=progress
                    if(a.durationSeconds-origin<0.65 || version!=token){ ready=null; return@scheduleWithFixedDelay }
                    val render=if(origin==start) full else Transition(rate,full.tail,full.head,((a.durationSeconds-origin)*rate).roundToInt())
                    target=render.handover.toDouble()/rate
                    val cut=(origin*rate).roundToLong()
                    val proc=render.callback({ (position(id)*rate).roundToLong()-cut },{version==token && serial==epoch},progress)
                    Diagnostics.note("render ready frames="+render.length)
                    synchronized(this){
                        if(version!=token)return@scheduleWithFixedDelay
                        val handle=bass.BASS_ChannelSetDSP(id,proc,null,100)
                        check(handle!=0)
                        callback=proc
                        attached=id to handle
                        channel=id
                        ready=h.currentPath
                        Diagnostics.note("DSP attached")
                    }
                }
                val pos=position(channel)
                if(previous>0 && (pos<previous-0.2 || pos>previous+2.0)){ relocate(); return@scheduleWithFixedDelay }
                previous=pos
                if(!reported && mixed.get()>0){ Diagnostics.note("PCM written"); reported=true }
                val elapsed=pos-origin
                val written=mixed.get()*0.5/a.sampleRate
                if(elapsed>0 && written>0 && pending==0 && now>=probeAt && serial==seek){
                    probeAt=now+150000000L
                    val span=a.durationSeconds-origin
                    val others=candidates().filter{it!=channel}
                    synchronized(this){
                        if(version==token && serial==seek && HostBridge.capture()==h){
                            val hit=others.firstOrNull { prime(bass,it,h.nextPath,b.sampleRate,span) }
                            if(hit!=null){
                                pending=hit
                                pendingOffset=(span*b.sampleRate).roundToLong()*8
                                pendingPath=h.nextPath
                                Diagnostics.note("preloaded native handoff frames="+pendingOffset/8)
                            } else Diagnostics.note("no idle preload candidates="+others.size)
                        }
                    }
                }
                if(pending!=0)return@scheduleWithFixedDelay
                val offset=if(elapsed>=target && written>=target-0.04) (minOf(elapsed,written)*1000).roundToLong() else -1L
                if(offset>=0 && serial==seek){
                    if(HostBridge.capture()!=h || version!=token || !api.isPlaying())error("changed")

                    Diagnostics.note("handoff mixedMs="+offset+" writtenFrames="+mixed.get()/2+" rate="+a.sampleRate)
                    synchronized(this){
                        if(version!=token)return@scheduleWithFixedDelay
                        if(api.getCurrentMediaItem()?.path!=h.currentPath || serial!=seek)return@scheduleWithFixedDelay
                    }
                    api.next()
                    synchronized(this){ if(version==token)reset() }
                    Diagnostics.note("next requested")
                    for(i in 1..130){
                        if(i>1)Thread.sleep(if(i<40)2 else 15)
                        if(Thread.currentThread().isInterrupted) break
                        val path=api.getCurrentMediaItem()?.path
                        if(path==h.nextPath && api.isPlaying()){
                            if(serial!=seek && clock>500)break
                            sendAligned(h.nextPath,offset,false)
                            break
                        }
                        if(path!=null && path!=h.currentPath && path!=h.nextPath)break
                    }
                }
            } catch(e:Throwable){ Diagnostics.note("mixer "+e.javaClass.simpleName+" "+e.stackTrace.firstOrNull()?.lineNumber); synchronized(this){ if(version==token)reset() } }
        },0,25,TimeUnit.MILLISECONDS)
    }
}










