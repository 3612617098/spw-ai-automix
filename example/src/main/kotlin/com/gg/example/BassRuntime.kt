package com.codex.aimix

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.WString
import java.io.File
import com.sun.jna.Pointer

object BassRuntime {
    private interface BassApi : Library {
        fun BASS_GetVersion(): Int
        fun BASS_Init(device: Int, frequency: Int, flags: Int, window: Pointer?, clsid: Pointer?): Boolean
        fun BASS_StreamCreateFile(mem: Boolean, file: WString, offset: Long, length: Long, flags: Int): Int
        fun BASS_ChannelGetInfo(handle: Int, info: ChannelInfo): Boolean
        fun BASS_ChannelGetData(handle: Int, buffer: FloatArray, length: Int): Int
        fun BASS_ChannelGetLength(h:Int,mode:Int):Long
        fun BASS_ChannelSetPosition(h:Int,pos:Long,mode:Int):Boolean
        fun BASS_StreamFree(handle: Int): Boolean
        fun BASS_Free(): Boolean
        fun BASS_ErrorGetCode(): Int
        fun BASS_PluginLoad(file: WString, flags: Int): Int
    }

    @com.sun.jna.Structure.FieldOrder("freq", "chans", "flags", "ctype", "origres", "plugin", "sample", "filename")
    class ChannelInfo : com.sun.jna.Structure() {
        @JvmField var freq: Int = 0
        @JvmField var chans: Int = 0
        @JvmField var flags: Int = 0
        @JvmField var ctype: Int = 0
        @JvmField var origres: Int = 0
        @JvmField var plugin: Int = 0
        @JvmField var sample: Int = 0
        @JvmField var filename: Pointer? = null
    }

    data class DecodedAudio(val sampleRate: Int, val channels: Int, val pcm: FloatArray,val duration:Double,val offset:Double)

    fun probe(): String? = runCatching {
        val resources = System.getProperty("compose.application.resources.dir")
            ?.let(::File)
            ?.takeIf(File::isDirectory)
            ?: return null
        if (!File(resources, "bass.dll").isFile) return null
        NativeLibrary.addSearchPath("bass", resources.absolutePath)
        val version = Native.load("bass", BassApi::class.java).BASS_GetVersion()
        if (version == 0) return null
        "BASS ${(version ushr 24) and 0xff}.${(version ushr 16) and 0xff}.${(version ushr 8) and 0xff}"
    }.getOrNull()

    fun head(path:String,rate:Int,seconds:Int):FloatArray {
        val a=decode(path,seconds+1)
        require(a.channels in 1..2 && a.pcm.size/a.channels>=seconds*a.sampleRate)
        return FloatArray(seconds*rate*2){ i ->
            val p=(i/2).toDouble()*a.sampleRate/rate
            val k=p.toInt()*a.channels+i%a.channels
            val f=p-p.toInt()
            (a.pcm[k]*(1-f)+a.pcm[(k+a.channels).coerceAtMost(a.pcm.lastIndex)]*f).toFloat()
        }
    }
    fun decode(path: String,limit:Int=0,tail:Boolean=false): DecodedAudio {
        val resources = File(System.getProperty("compose.application.resources.dir")
            ?: error("Salt Player resource path is unavailable"))
        NativeLibrary.addSearchPath("bass", resources.absolutePath)
        val api = Native.load("bass", BassApi::class.java)
        val version = api.BASS_GetVersion()
        check(version != 0) { "BASS is unavailable" }
        val initializedHere = api.BASS_Init(0, 44100, 0, null, null)
        check(initializedHere || api.BASS_ErrorGetCode() == 14) { "BASS initialization failed" }
        try {
            listOf("bassflac.dll", "bassopus.dll", "bassalac.dll", "bassape.dll", "bassdsd.dll").forEach { plugin ->
                val pluginFile = File(resources, plugin)
                if (pluginFile.isFile) api.BASS_PluginLoad(WString(pluginFile.absolutePath), Int.MIN_VALUE)
            }
            val handle = api.BASS_StreamCreateFile(false, WString(path), 0, 0, Int.MIN_VALUE or 0x200000 or 256)
            check(handle != 0) { "BASS could not decode $path" }
            try {
                val info = ChannelInfo()
                check(api.BASS_ChannelGetInfo(handle, info)) { "BASS could not read audio format" }
                val stride=4*info.chans
                val length=api.BASS_ChannelGetLength(handle,0)
                require(length>0 && stride>0 && info.freq>0)
                val full=length/stride
                val size=if(limit>0) minOf(full,limit.toLong()*info.freq) else full
                val first=if(tail) full-size else 0L
                if(first>0) check(api.BASS_ChannelSetPosition(handle,first*stride,0)){"tail seek failed"}
                var left=size*info.chans
                val frames = mutableListOf<FloatArray>()
                while(left>0) {
                    val block = FloatArray(minOf(left,8192L).toInt())
                    val bytes = api.BASS_ChannelGetData(handle, block, (block.size * 4) or 0x40000000)
                    if (bytes == -1 || bytes == 0) break
                    val count = (bytes / 4).coerceIn(0, block.size)
                    if (count == 0) break
                    left-=count
                    frames += block.copyOf(count)
                }
                val pcm = FloatArray(frames.sumOf { it.size })
                var offset = 0
                frames.forEach { it.copyInto(pcm, offset); offset += it.size }
                return DecodedAudio(info.freq, info.chans, pcm,full.toDouble()/info.freq,first.toDouble()/info.freq)
            } finally {
                api.BASS_StreamFree(handle)
            }
        } finally {
            if (initializedHere) api.BASS_Free()
        }
    }
}


