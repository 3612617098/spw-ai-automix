@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package com.codex.aimix
import java.awt.*
import javax.swing.*

class Badge {
    private var popup:JWindow?=null
    @Volatile private var expanded=false
    private val dot=object:JComponent(){
        override fun paintComponent(g:Graphics){
            val pen=g.create() as Graphics2D
            pen.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON)
            pen.color=foreground
            pen.fill(java.awt.geom.Ellipse2D.Double(1.0,1.0,8.0,8.0))
            pen.dispose()
        }
    }
    private val timer=Timer(120){ refresh() }
    @Volatile var visible=true
    @Volatile var message="等待曲目"
    @Volatile var track:String?=null
    fun start(){
        runCatching {
            com.xuncorp.spw.workshop.api.WorkshopApi.hookRegistrar.hookMethod("com.xuncorp.voxzen.ui.component.PlayerSheetState","\u0529",emptyList()){
                after { call ->
                    val open=call.result==true
                    if(expanded!=open){
                        expanded=open
                        if(!open) SwingUtilities.invokeLater { popup?.isVisible=false }
                    }
                }
            }
        }.onFailure { Diagnostics.note("sheet unavailable "+it.javaClass.simpleName) }
        SwingUtilities.invokeLater { timer.start() }
    }
    fun stop()=SwingUtilities.invokeLater { timer.stop(); popup?.dispose(); popup=null }
    private fun refresh() {
        val frame=Frame.getFrames().filter { it.isShowing && it.width>=650 && it.height>=400 &&
            it.extendedState and Frame.ICONIFIED == 0 && it.javaClass.name.contains("Compose",true) }
            .maxByOrNull { it.width.toLong()*it.height }
        if(!expanded || !visible || frame==null || !frame.isActive) { popup?.isVisible=false; return }
        val item=runCatching { com.xuncorp.spw.workshop.api.WorkshopApi.playback.getCurrentMediaItem() }.getOrNull()
        if(item==null){ popup?.isVisible=false; return }
        if(popup?.owner!==frame){
            popup?.dispose()
            popup=JWindow(frame).apply{
                focusableWindowState=false
                setAutoRequestFocus(false)
                background=Color(0,0,0,0)
                rootPane.isOpaque=false
                layeredPane.isOpaque=false
                contentPane=dot
                setSize(10,10)
            }
        }
        val w=popup!!
        val width=frame.getFontMetrics(Font("Microsoft YaHei UI",Font.BOLD,16)).stringWidth(item.title)
        dot.foreground=if(Mixer.ready==item.path) Color(42,210,125) else Color(247,76,81)
        dot.repaint()
        w.setLocation(frame.x+frame.width/2-300+width.coerceAtMost(156)+7,frame.y+frame.height-69)
        w.isVisible=true
    }
}

