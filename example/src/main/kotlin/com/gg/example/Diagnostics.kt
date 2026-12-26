package com.codex.aimix
import java.nio.file.*
object Diagnostics {
    private var last=""
    private val file=Path.of(System.getenv("LOCALAPPDATA"),"Codex","SpwAiAutomix","status.log")
    @Synchronized fun note(msg:String) {
        if(msg==last)return
        last=msg
        runCatching {
            Files.createDirectories(file.parent)
            if(Files.exists(file) && Files.size(file)>131072) Files.move(file,file.resolveSibling("previous.log"),StandardCopyOption.REPLACE_EXISTING)
            Files.writeString(file,""+java.time.LocalDateTime.now()+" "+msg+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND)
        }
    }
}
