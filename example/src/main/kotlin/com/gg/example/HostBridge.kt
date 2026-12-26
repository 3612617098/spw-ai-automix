package com.codex.aimix

import com.xuncorp.spw.workshop.api.WorkshopApi

data class HostSnapshot(
    val currentPath: String?,
    val nextPath: String?,
    val queueMode: String?,
    val queueIndex: Int?
)

/** Reads current playback through the public API and the host queue snapshot through reflection. */
object HostBridge {
    private const val CONTROLLER = "com.xuncorp.voxzen.service.PlaybackController"

    fun capture(): HostSnapshot {
        val current = runCatching { WorkshopApi.playback.getCurrentMediaItem()?.path }.getOrNull()
        val queue = runCatching { readQueue() }.onFailure { Diagnostics.note("queue "+it.javaClass.simpleName) }.getOrNull()
        val mode = queue?.let { readProperty(it, "mode")?.toString() }
        val random = mode?.contains("random", ignoreCase = true) == true
        val list = queue?.let { readProperty(it, if (random) "randomQueue" else "normalQueue") as? List<*> }
        val index = queue?.let {
            (readProperty(it, if (random) "randomIndex" else "normalIndex") as? Number)?.toInt()
        }
        val active = list?.let { items ->
            if (index != null && index in items.indices && itemPath(items[index])?.equals(current,true)==true) index
            else items.indices.firstOrNull { itemPath(items[it])?.equals(current,true)==true }
        }
        val next = if (active != null && mode?.contains("single",true)!=true) itemPath(list.getOrNull(active+1)) else null
        if (next == null && queue != null && current != null && (active==null || mode==null)) {
            val raw=queue.toString()
            return parseSnapshot(raw,current) ?: HostSnapshot(current,null,mode,index).also { Diagnostics.note("queue fields mode="+raw.contains("mode=")+" path="+raw.contains("path=")+" normal="+raw.contains("normalQueue=")) }
        }
        return HostSnapshot(current, next, mode, index)
    }

    fun parseSnapshot(text:String,current:String):HostSnapshot? {
        val mode=Regex("""\bmode=([\w.]+)""").find(text)?.groupValues?.get(1) ?: return null
        if(mode.contains("single",true) || mode.contains("repeatone",true)) return null
        val prefix=if(mode.contains("random",true) || mode.contains("shuffle",true)) "random" else "normal"
        val index=Regex(prefix+"""Index=(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val section=text.substringAfter(prefix+"Queue=[","").substringBefore("], ").removeSuffix("])")
        val quoted=Regex("""\bpath='(.+?)'\)\)""").findAll(section).map{it.groupValues[1]}.take(index+2).toList()
        val paths=if(quoted.isNotEmpty()) quoted else Regex("""(?:\bpath=|^|, )([A-Za-z]:\\[^\r\n]*?\.(?:flac|wav|mp3|m4a|ape|ogg|opus|dsf|alac|aiff|wma))(?=, |\)|\]|$)""",RegexOption.IGNORE_CASE)
            .findAll(section).map { it.groupValues[1] }.take(index+2).toList()
        if(!current.equals(paths.getOrNull(index),true)) return null
        return HostSnapshot(current,paths.getOrNull(index+1),mode,index)
    }

    fun controllerType()=listOf(WorkshopApi.playback.javaClass.classLoader,WorkshopApi::class.java.classLoader,Thread.currentThread().contextClassLoader,ClassLoader.getSystemClassLoader()).firstNotNullOf { loader -> runCatching { Class.forName(CONTROLLER,false,loader) }.getOrNull() }
    private fun readQueue(): Any? {
        val type = controllerType()
        val controller = type.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null) ?: return null
        val getter = type.methods.firstOrNull {
            it.name == "getPlaybackQueueState" && it.parameterCount == 0
        } ?: return null
        getter.trySetAccessible()
        val flow = getter.invoke(controller) ?: return null
        return readProperty(flow, "value") ?: flow
    }

    private fun itemPath(item: Any?): String? {
        if (item == null) return null
        if (item is String) return item
        return readProperty(item, "path")?.toString()
            ?: readProperty(item, "file")?.toString()
            ?: readProperty(item, "uri")?.toString()
    }

    private fun readProperty(target: Any, name: String): Any? {
        val getter = "get" + name.replaceFirstChar { it.uppercase() }
        target.javaClass.methods.firstOrNull { it.name == getter && it.parameterCount == 0 }?.let { method ->
            return runCatching { method.trySetAccessible()
                method.invoke(target) }.getOrNull()
        }
        val field = generateSequence(target.javaClass as Class<*>?) { it.superclass }
            .mapNotNull { type -> type.declaredFields.firstOrNull { it.name == name } }
            .firstOrNull()
        return field?.let { runCatching { it.isAccessible = true; it.get(target) }.getOrNull() }
    }
}






