package local.relay.voice;

import java.io.File;

/** Capture the index row and the audio it describes when the user opens the prompt. */
final class ClipRemoval {
    final String id,record;
    final File file;
    final boolean present,hasText;
    final long bytes,modified;
    ClipRemoval(File folder,String id,String record,boolean hasText){
        this.id=id;this.record=record;this.hasText=hasText;
        file=RecordingIndex.path(folder,id);
        present=file!=null&&file.isFile();
        bytes=present?file.length():0;modified=present?file.lastModified():0;
    }
    boolean canKeepText(){return present&&hasText;}
    String problem(String current,boolean pinned,boolean working,String playing,boolean keepText){
        if(pinned)return "Unpin the recording first.";
        if(working||id.equals(playing))return "Wait for playback or transcription to finish.";
        if(file==null||record==null||record.isEmpty()||!record.equals(current)||
            (keepText&&!canKeepText())||file.exists()!=present||
            (present&&(!file.isFile()||file.length()!=bytes||file.lastModified()!=modified)))
            return "Recording changed. Reopen it before deleting.";
        return "";
    }
}
