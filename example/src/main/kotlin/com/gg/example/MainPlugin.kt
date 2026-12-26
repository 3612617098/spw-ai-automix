@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package com.codex.aimix
import com.xuncorp.spw.workshop.api.*
import com.xuncorp.spw.workshop.api.config.*
import java.util.concurrent.*
import java.util.function.Consumer
import javax.swing.SwingUtilities

class MainPlugin(pluginContext: PluginContext): SpwPlugin(pluginContext) {
    private val badge=Badge()
    private data class Settings(val device:String,val enabled:Boolean,val ahead:Boolean,val cache:Boolean,val toast:Boolean,val mix:Boolean)
    private lateinit var manager:ConfigManager
    private lateinit var worker:ScheduledExecutorService
    @Volatile private var settings:Settings?=null
    private val listener=Consumer<ConfigHelper> { c ->
        c.reload()
        
        badge.visible=c.get("badge",true)
        val changed=Settings(c.get("device","gpu"),c.get("enabled",true),c.get("ahead",true),c.get("cache",true),c.get("toast",false),c.get("mix",true))
        if(settings!=changed) Mixer.reset()
        settings=changed
    }
    override fun start() {
        Diagnostics.note("0.8.5 started")
        manager=WorkshopApi.manager.createConfigManager()
        listener.accept(manager.getConfig())
        manager.addConfigChangeListener(listener)
        
        badge.start()
        if(settings?.toast==true) show(if(settings?.enabled==true) "AI 节拍分析已开启" else "自动分析已关闭", false)
        val executor=Executors.newSingleThreadScheduledExecutor { Thread(it,"AI beat").apply { isDaemon=true } }
        worker=executor
        var last:Pair<Settings,HostSnapshot>?=null
        var models:BeatModels?=null
        var retry=0L
        executor.scheduleWithFixedDelay({
            try {
                val s=settings ?: return@scheduleWithFixedDelay
                if((last!=null && last?.first?.device!=s.device) || !s.enabled) {
                    models?.close()
                    models=null
                }

                if(!s.enabled) { badge.track=null; badge.message="自动分析已关闭"; last=null; return@scheduleWithFixedDelay }
                val h=HostBridge.capture()
                val current=h.currentPath
                if(current==null){ last=null; badge.track=null; badge.message="等待曲目"; return@scheduleWithFixedDelay }
                val key=s to h
                if(key==last && (Mixer.ready!=null || System.nanoTime()<retry)) {

                    return@scheduleWithFixedDelay
                }
                Mixer.reset()
                Diagnostics.note("current found next="+(h.nextPath!=null)+" index="+h.queueIndex)
                badge.message="准备模型"
                badge.track=current
                last=key
                retry=System.nanoTime()+TimeUnit.MINUTES.toNanos(2)
                val m=models ?: BeatModels.open(s.device).also { models=it }
                val engine=AudioAnalysis(m)
                val reports=mutableListOf<AnalysisReport>()
                val results=listOfNotNull(current,h.nextPath?.takeIf { s.ahead }).distinct().map {
                    if(executor.isShutdown || settings!=s) return@scheduleWithFixedDelay
                    badge.message=if(it==current) "当前曲解析中…" else "当前曲已解析 · 下一首解析中…"
                    val r=engine.analyze(it,s.cache,it==current)
                    if(r.downbeats.count { seq -> seq.isNotEmpty() }<2) Diagnostics.note("sparse edge: allow timed fade")
                    Diagnostics.note("track "+reports.size+" "+r.device+" cache="+r.cacheHit+" rate="+r.sampleRate)
                    reports.add(r)
                    val bpm=r.beats.flatMap { a -> a.asList().zipWithNext { x,y -> y-x } }.filter { d -> d in 0.25f..2f }.sorted()
                    val rate=bpm.getOrNull(bpm.size/2)?.let { d -> (60/d).toInt().toString() } ?: "未知"
                    (if(r.cacheHit) "缓存" else m.executionProvider)+" $rate BPM"
                }
                if(executor.isShutdown || settings!=s || HostBridge.capture()!=h) { last=null; return@scheduleWithFixedDelay }
                badge.message=when {
                    !s.ahead -> "当前曲已解析 · 预分析已关"
                    h.nextPath==null -> "当前曲已解析 · 下一首未知"
                    results.size<2 -> "当前曲已解析 · 重复曲目"
                    else -> "两首节拍解析完成"
                }+" · "+results.joinToString(" → ")
                if(s.mix && reports.size==2 && !executor.isShutdown) Mixer.arm(h,reports[0],reports[1])
                retry=if(h.nextPath==null || !s.mix || reports.size!=2) Long.MAX_VALUE else System.nanoTime()+TimeUnit.SECONDS.toNanos(30)
                if(s.toast && settings==s && !executor.isShutdown) show(results.joinToString(" → ")+if(s.ahead && h.nextPath==null) " · 未识别下一首" else "",false)
            } catch(e:Throwable) {
                badge.message=when {
                    e.message=="节拍不足" -> "节拍不足，无法衔接"
                    models==null -> "模型加载失败 · 请重启播放器"
                    else -> "解析失败 · 未就绪"
                }
                Diagnostics.note(badge.message+" "+e.javaClass.simpleName+" "+e.stackTrace.firstOrNull()?.lineNumber)
                if(!executor.isShutdown && settings?.toast==true) show(badge.message+" "+(e.message ?: e.javaClass.simpleName).take(160),true)
            }
        },0,800,TimeUnit.MILLISECONDS)
        cleanup={ models?.close() }
    }
    private var cleanup:()->Unit={}
    override fun stop() {
        Mixer.stop()

        badge.stop()
        manager.removeConfigChangeListener(listener)
        settings=null
        worker.execute(cleanup)
        worker.shutdown()
    }
    private fun show(msg:String,error:Boolean) {
        SwingUtilities.invokeLater { WorkshopApi.ui.toast(msg,if(error) WorkshopApi.Ui.ToastType.Error else WorkshopApi.Ui.ToastType.Success) }
    }
}





























