package local.relay.voice;

/** A P25 reflector repeats its talkgroup, source and algorithm across an
 * eighteen-frame pair. Never infer a new station from an earlier call. */
final class P25Stream {
    interface Sink extends ReflectorOrder.Playback {
        void activity();
        default void opening(int millis){}
        default boolean pauseP25Decoder(){return false;}
        void audio(int source,byte[] imbe);
        default void audioAt(int source,byte[] imbe,long arrived){audio(source,imbe);}
        default void p25Audio(int source,byte[] imbe,long arrived){audioAt(source,imbe,arrived);}
        default void p25Audio(int source,byte[] imbe,long arrived,long ready){p25Audio(source,imbe,arrived);}
    }
    // Receiver writes only. The settings page reads these totals without
    // retaining caller identifiers, audio or packet payloads.
    static final class Stats {
        volatile int accepted,incomplete,rejected,grouped;
        volatile int shortEnds,partialStarts,gaps;
        volatile long shortFrames;
        String detail(){
            return "Incomplete blocks  ·  "+shortEnds+" short endings  ·  "+partialStarts+
                " missing starts  ·  "+gaps+" other gaps";
        }
        String summary(){
            return accepted+" verified  ·  "+incomplete+" incomplete  ·  "+rejected+" filtered  ·  "+grouped+" grouped arrivals";
        }
    }
    final Stats stats=new Stats();
    private boolean grouped,secondBurst,jitter,spacedOpening;
    final P25 radio;
    final Sink sink;
    private final P25.Frame[] frames=new P25.Frame[18];
    private int last=-1,speaker,provisional=-1;
    private boolean verified;
    private int pausedSpeaker;
    private long lastSpeech;
    private long playoutTime;
    private static final int MAX_AUDIO_AGE_MS=1200;
    private static final int CALLER_MS=1400;
    private long seen,deadline,openingAt,burstUntil;
    private static final int REORDER_MS=45,BURST_MS=90,IDLE_MS=650;
    // The opening cannot play before the algorithm marker in the second
    // half. Allow more time there and inside a confirmed nine-word burst.
    // A repaired gap or two adjacent words less than half a frame
    // apart also indicate variable delivery. Keep END separately bounded.
    private boolean splitGap(){
        // A missing suffix keeps the cursor in the opening. Extend only
        // for an actual hole inside the second burst, never the suffix
        // alone. The deadline stays anchored to the first held record.
        if(last<4||last>=8||high<=9||high>=18||
           frames[2]==null||frames[3]==null||frames[4]==null)return false;
        for(int i=9;i<high;i++)if(pending[i]==null)return true;
        return false;
    }
    private long gapDeadline(){
        boolean inBurst=high>=0&&(high<9||secondBurst&&high<18||splitGap());
        // In paced speech a gap can span the midpoint before any other
        // jitter has been observed. Keep the opening window through slot
        // nine. Audio still waits for the later clear-voice marker.
        boolean midpoint=spacedOpening&&last>=4&&last<=8&&high>=9&&high<18;
        boolean spaced=midpoint||high>=0&&(last>=8||spacedOpening)&&jitter;
        return (inBurst||spaced)&&!ending?deadline+(BURST_MS-REORDER_MS):deadline;
    }
    // Positions 18..26 keep the next opening apart from a delayed tail.
    // Only queue source and later words after seeing an opening slot.
    private final P25.Frame[] pending=new P25.Frame[27];
    private final long[] arrived=new long[pending.length];
    private int high=-1,restored=-1;
    private boolean ending;
    private long tailUntil=Long.MIN_VALUE;
    private long previousEndUntil=Long.MIN_VALUE;
    private final P25.Frame[] previousTail=new P25.Frame[4];
    private void discardHeld(){
        if(high>=0)java.util.Arrays.fill(pending,0,high+1,null);
        high=-1;ending=false;
    }
    P25Stream(P25 radio,Sink sink){this.radio=radio;this.sink=sink;}
    boolean active(){return last>=0;}
    private void closeSpeaker(){
        if(speaker!=0||pausedSpeaker!=0)sink.audio(speaker!=0?speaker:pausedSpeaker,null);
        speaker=pausedSpeaker=0;
    }
    private void pauseSpeaker(boolean closeIfUnsupported){
        // Keep only the identity. No word from the next cycle is eligible
        // until fresh group, source and clear-voice controls all validate.
        if(speaker==0)return;
        if(!sink.pauseP25Decoder()){
            if(closeIfUnsupported)closeSpeaker();
            return;
        }
        pausedSpeaker=speaker;
        speaker=0;
    }
    private void dropout(){
        discardHeld();pauseSpeaker(true);clear(false);
    }
    private void clear(boolean explicitEnd){
        if(last>=0){
            if(verified)stats.accepted++;
            else if(frames[2]==null||frames[3]==null||frames[4]==null||frames[14]==null){
                // Count a short ending only when an actual terminator
                // follows a continuous prefix before the algorithm marker.
                boolean prefix=explicitEnd&&last<14;
                for(int i=0;prefix&&i<=last;i++)prefix=frames[i]!=null;
                if(prefix){stats.shortFrames+=last+1;stats.shortEnds++;}
                else if(frames[0]==null&&frames[1]==null&&frames[2]==null)stats.partialStarts++;
                else stats.gaps++;
                stats.incomplete++;
            }
            else stats.rejected++;
            if(grouped)stats.grouped++;
        }
        sink.opening(0);
        grouped=secondBurst=jitter=spacedOpening=false;
        java.util.Arrays.fill(frames,null);
        last=-1;verified=false;restored=provisional=-1;
    }
    void end(){discardHeld();closeSpeaker();clear(false);}
    long waitMillis(long now){
        long wait=high>=0||ending?Math.max(1,gapDeadline()-now):
            active()?Math.max(1,seen+IDLE_MS-now):Long.MAX_VALUE;
        return pausedSpeaker==0?wait:Math.min(wait,Math.max(1,lastSpeech+CALLER_MS-now));
    }
    private void nextBlock(){
        // Repeated prefixes can keep the socket busy without ever reaching
        // slot 14. Retire decoder state at the first unverified rollover.
        if(!verified)pauseSpeaker(false);
        previousEndUntil=verified?seen+120:Long.MIN_VALUE;
        if(verified)System.arraycopy(frames,14,previousTail,0,4);
        if(verified)for(int k=last+1;k<18;k++)emit(k);
        clear(false);
    }
    // A new opening may overtake the previous algorithm marker. Keep
    // its slots separate until both blocks pass their own verification.
    private boolean headerAhead(int index,long now){
        if(last<9||last>=17||now-seen>120)return false;
        if(high>=18)return index<=8;
        if(last>=14&&!verified)return false;
        if(last<14&&(frames[2]==null||frames[3]==null||frames[4]==null))return false;
        if(index<=2&&(verified||high>=15))return true;
        return index<=3&&last>=13&&spacedOpening&&jitter&&now-openingAt>=240;
    }
    private void enqueue(P25.Frame frame,int position,long now){
        if(pending[position]!=null)return;
        if(high<0)deadline=now+REORDER_MS;
        if(position>=4&&position<=8&&now-openingAt>=40)spacedOpening=true;
        arrived[position]=now;
        pending[position]=frame;
        high=Math.max(high,position);
        seen=now;
        for(int k=last+1;k<=high;k++)if(pending[k]==null){
            if(k>position&&(spacedOpening||high<9||k>=18)){
                // Only a repaired prefix can expose a different hole.
                // Anchor that hole to the earliest packet beyond it.
                // More packets behind the same hole cannot extend it.
                long first=now;
                for(int j=k+1;j<=high;j++)if(pending[j]!=null)first=Math.min(first,arrived[j]);
                deadline=first+REORDER_MS;
                jitter=true;
            }
            return;
        }
        flush();
        jitter=true;
        restored=position%18;
    }
    // Only slot 17 can still belong to the old caller after a complete
    // prefix through 16. Stop at the reply's group or source record.
    private boolean finalWordPending(){
        return last==16&&high<21;
    }
    private boolean completeTail(){
        for(int k=last+1;k<=17;k++)if(pending[k]==null)return false;
        return true;
    }
    // Move only the reply into a fresh block, retaining its own clock.
    private void finishBeforeOpening(){
        int stop=high;
        high=17;
        ending=false;
        flush();
        closeSpeaker();
        clear(true);
        openingAt=Long.MAX_VALUE;
        for(int j=18;j<=stop;j++){
            if(pending[j]==null)continue;
            openingAt=Math.min(openingAt,arrived[j]);
            pending[j-18]=pending[j];
            arrived[j-18]=arrived[j];
            pending[j]=null;
        }
        high=stop-18;
        // The first word starts the block, but only an arrival beyond
        // the first missing slot starts its reorder window.
        for(int j=0;j<high;j++)if(pending[j]==null){
            long first=arrived[high];
            for(int k=j+1;k<high;k++)if(pending[k]!=null)first=Math.min(first,arrived[k]);
            deadline=first+REORDER_MS;
            return;
        }
        flush();
    }
    // The next half can start while the new opening still has a hole.
    // Finish only the verified tail and move the reply into its own slots.
    // Keep the existing gap clock and require fresh controls for playback.
    private void promoteReply(){
        if(!verified||high<23||!completeTail())return;
        for(int k=18;k<=22;k++)if(pending[k]==null)return;
        for(int k=last+1;k<=17;k++){
            store(pending[k],k);
            pending[k]=null;
        }
        nextBlock();
        openingAt=seen;
        for(int k=18;k<=high;k++){
            if(pending[k]!=null)openingAt=Math.min(openingAt,arrived[k]);
            pending[k-18]=pending[k];
            arrived[k-18]=arrived[k];
            pending[k]=null;
        }
        high-=18;
        for(int k=0;k<=high&&pending[k]!=null;k++){
            store(pending[k],k);
            pending[k]=null;
        }
        jitter=true;
    }
    private void flush(){
        if(ending&&high>=18){finishBeforeOpening();return;}
        boolean close=ending;
        boolean crossed=false;
        for(int k=last+1;k<=high;k++){
            if(pending[k]==null)continue;
            if(k>=18&&!crossed){
                nextBlock();
                openingAt=seen;
                for(int j=k;j<=high;j++)if(pending[j]!=null)openingAt=Math.min(openingAt,arrived[j]);
                crossed=true;
            }
            store(pending[k],k%18);
        }
        discardHeld();
        if(close){closeSpeaker();clear(true);}
    }
    // A lost packet and a reordered packet can share the queue.
    // Commit expired losses only through the last contiguous word
    // before a younger gap. Never roll an END or duplicate forward.
    private boolean keepYoungerGap(long now){
        // A lost opening word can keep the entire first burst queued.
        // Its next gap needs its own deadline even before the first repair.
        if(ending||high<0||!jitter&&high>=9)return false;
        long first=Long.MAX_VALUE;
        int cut=-1;
        long anchor=0;
        for(int i=high;i>last+1;i--){
            if(pending[i]!=null)first=Math.min(first,arrived[i]);
            else if(pending[i-1]!=null&&now-first<BURST_MS&&first+REORDER_MS>deadline){
                cut=i;anchor=first;
            }
        }
        if(cut<0)return false;

        for(int i=last+1;i<cut;i++){
            if(i==18){nextBlock();openingAt=anchor;}
            if(pending[i]!=null)store(pending[i],i%18);
            pending[i]=null;
        }
        if(cut>=18){
            if(cut==18){nextBlock();openingAt=anchor;}
            for(int i=cut;i<=high;i++){
                pending[i-18]=pending[i];
                arrived[i-18]=arrived[i];
                pending[i]=null;
            }
            high-=18;
        }
        jitter=true;
        deadline=anchor+REORDER_MS;
        return true;
    }
    // A selector may wake just as the gap expires. Only recover one
    // missing speech word inside this block, within one IMBE frame.
    // Never use late metadata to validate a block or cross an END or rollover.
    int repairSlot(long now){
        if(ending||last<4||high<=last+1||high>=18)return -1;
        long late=now-gapDeadline();
        if(late<0||late>=20)return -1;
        int hole=-1;
        for(int i=last+1;i<high;i++)if(pending[i]==null){
            if(i==14||hole>=0)return -1;
            hole=i;
        }
        return hole;
    }
    void fromSocket(P25.Frame frame,long now){
        frame.playbackGuard=sink.radioPlaybackGuard();
        int slot=frame.type-0x62;
        if(slot>=5&&slot==repairSlot(now)){
            playoutTime=now;
            frame.receivedAt=now;
            sink.activity();
            enqueue(frame,slot,now);
        }else accept(frame,now);
    }
    void expire(long now){
        playoutTime=now;
        // A trickle of opening words can also defer rollover. Only
        // validated voice can keep the previous decoder alive.
        if(!verified&&speaker!=0&&now-lastSpeech>=IDLE_MS)pauseSpeaker(false);
        if(pausedSpeaker!=0&&now-lastSpeech>=CALLER_MS)closeSpeaker();
        if((high>=0||ending)&&now>=gapDeadline()&&!keepYoungerGap(now))flush();
        if(active()&&now-seen>=IDLE_MS)dropout();
        if(pausedSpeaker!=0&&now-lastSpeech>=CALLER_MS)closeSpeaker();
    }
    private boolean stale(P25.Frame frame){
        return playoutTime-frame.receivedAt>=MAX_AUDIO_AGE_MS;
    }
    private void emit(int slot){
        // Verification needs the entire block, including control fields
        // received during the call. Only send fresh words to the decoder.
        P25.Frame frame=frames[slot];
        if(frame!=null){
            if(!stale(frame)&&!sink.retiredAudio(frame.playbackGuard)){
                // The latest socket read may belong to a different, still
                // unverified block. Reordered words keep their arrival times.
                lastSpeech=Math.max(lastSpeech,frame.receivedAt);
                sink.p25Audio(speaker,frame.voice,frame.receivedAt,playoutTime);
            }
            return;
        }
        // A missing word has no guard. Do not synthesize across a call.
        // A gap ages from the word that revealed it. For a missing
        // suffix only the preceding word is available.
        P25.Frame anchor=null;
        for(int i=slot-1;i>=0;i--)if(frames[i]!=null){
            if(sink.retiredAudio(frames[i].playbackGuard))return;
            anchor=frames[i];
            break;
        }
        for(int i=slot+1;i<frames.length;i++)if(frames[i]!=null){
            if(sink.retiredAudio(frames[i].playbackGuard))return;
            anchor=frames[i];
            break;
        }
        if(anchor==null||stale(anchor))return;
        sink.p25Audio(speaker,new byte[0],anchor.receivedAt,playoutTime);
    }
    private void verify(){
        // Require group voice, matching destination, a fresh source and clear voice.
        if(frames[2]==null||(frames[2].field&0xff0040)!=0||
            frames[3]==null||frames[3].field!=radio.group||frames[4]==null||
            frames[4].field==0||frames[4].field==radio.source||
            frames[14]==null||frames[14].field!=0x800000){
            sink.opening(0);pauseSpeaker(true);return;
        }
        int next=frames[4].field;
        boolean continuing=speaker==next;
        if(!continuing){
            // Never attribute an ambiguous word to a different station.
            if(provisional>=0)frames[provisional]=null;
            if(pausedSpeaker==next)pausedSpeaker=0;
            else closeSpeaker();
        }
        speaker=next;verified=true;
        // Once the same caller is verified again, count missing opening
        // words like any other gap. Otherwise each loss shortens playback
        // by 20 ms until the audio buffer runs dry.
        int first=0;
        if(!continuing)while(frames[first]==null)first++;
        for(int k=first;k<=last;k++)emit(k);
        sink.opening(0);
    }
    private boolean completeOpening(){
        if(last!=8)return false;
        for(int i=0;i<=8;i++)if(frames[i]==null)return false;
        return true;
    }
    // END can overtake the last voice words while an older gap still
    // holds the clear-voice marker. Only use metadata already received.
    // Without END, wait for a continuous prefix before crossing blocks.
    private void verifyQueuedMarker(long now,boolean end){
        if(last<4||last>=14||high<14||now-seen>120)return;
        if(end&&pending[14]==null)return;
        // Slot 8 can be queued behind a higher slot. Accept a
        // complete queued opening. Live rollover needs the prefix through 13.
        if(last<8){
            for(int k=last+1;k<=8;k++)if(pending[k]==null)return;
        }
        if(!end){
            if(high<15)return;
            for(int k=last+1;k<14;k++)if(pending[k]==null)return;
        }
        // A repaired prefix can still be queued while waiting for slot 14.
        // Commit only contiguous words so headerAhead can keep the reply
        // separate. No audio is emitted until the marker itself arrives.
        int through=pending[14]==null?13:14;
        for(int k=last+1;k<=through;k++){
            if(pending[k]!=null)store(pending[k],k);
            pending[k]=null;
        }
        if(!end||!verified)return;
        // The gap before the marker is settled. Time the first missing
        // tail word from the earliest later arrival, bounded by END.
        int gap=15;
        while(gap<=17&&pending[gap]!=null)gap++;
        if(gap==18){
            if(high==17)flush();
            return;
        }
        long first=now;
        for(int k=gap+1;k<=high;k++)if(pending[k]!=null)first=Math.min(first,arrived[k]);
        deadline=first+REORDER_MS;
        if(high==14)high=-1;
    }
    void accept(P25.Frame frame,long now){
        frame.receivedAt=now;
        expire(now);
        if(frame.type==P25.END){
            // END is unnumbered. Only accept trailing voice in the current
            // validated block. Never use late metadata to authorize a call.
            if(ending)return;
            if(now<tailUntil&&speaker==0&&last<4&&high<4)return;
            verifyQueuedMarker(now,true);
            tailUntil=now+REORDER_MS;
            // The previous block finished, but its END was overtaken by
            // the next opening. Close the old speaker only. The new
            // opening still needs its own source and algorithm marker.
            if(speaker!=0&&now<=previousEndUntil&&last<4&&high<4&&
               (last>=0||high>=0)&&now-openingAt<BURST_MS){
                closeSpeaker();
                return;
            }
            if(verified&&last<17&&now-seen<=120&&(high<18||high<22&&now-seen<BURST_MS)){
                // A paced opening can overtake END and the last word.
                // Keep longer ambiguous tails isolated from the new call.
                if(high>=18&&(completeTail()||!finalWordPending()&&(!jitter||!spacedOpening))){
                    finishBeforeOpening();
                    return;
                }
                ending=true;
                if(high<0)deadline=tailUntil;
                // Keep the original gap clock. Later holes and stale
                // tail suppression are bounded by the first END.
                // A compressed opening can resume normal pacing. END itself
                // can cross the burst deadline before the next voice word.
                if(secondBurst&&now>=burstUntil&&jitter&&spacedOpening)secondBurst=false;
                if(secondBurst)deadline=Math.max(deadline,burstUntil);
                else if(jitter&&spacedOpening){
                    deadline+=BURST_MS-REORDER_MS;
                    tailUntil=now+BURST_MS;
                }
                tailUntil=Math.max(tailUntil,deadline);
                return;
            }
            flush();closeSpeaker();clear(true);return;
        }
        int index=frame.type-0x62;
        // A completed cycle can still send duplicates into the next
        // opening. Never let an old marker validate a different station.
        // Check before changing gap timers or extending busy status.
        if(index>=14&&!ending){
            if(last==17&&verified&&now-seen<=120&&
                (frames[index]==null||matches(frame,frames[index])))return;
            // Concealed speech has no bytes to match. Keep it out of an
            // incomplete opening, but allow the next nine-word batch.
            if(last<8&&high<8&&now<=previousEndUntil&&previousTail[index-14]==null)return;
            if(last<9&&high<9&&now<=previousEndUntil&&matches(frame,previousTail[index-14]))return;
        }
        // A late algorithm marker or voice word after END cannot open a call or jump over the
        // new header. Allow a second nine-frame batch once slot 8 arrives.
        // A packet can arrive just as expiry promotes the next opening.
        // Reject old tail slots for one burst beyond the repair deadline.
        // This does not extend END handling or the wait for any gap.
        if(index>=14&&now<tailUntil+BURST_MS&&last<8&&high<8)return;
        // A delayed first-batch duplicate must not flush a repairable
        // second-batch gap. Once a new opening is queued, the slot may
        // legitimately carry identical speech in the next cycle.
        if(index>=5&&index<=8&&high>=9&&high<18&&now-seen<=120&&
                matches(frame,frames[index]))return;
        // A second burst ends the extra opening window. Resolve any old
        // gap first so the normal interval and rollover checks still run.
        if(index>=9&&high>=0&&high<9&&!spacedOpening){
            if(now-openingAt<120&&now-openingAt>=40)spacedOpening=true;
            else if(now>=deadline&&now-seen>=REORDER_MS)flush();
        }
        sink.activity();
        if(ending){
            // Keep a fresh opening in the separate reply slots. Its arrival
            // must neither drain the old caller nor extend the END deadline.
            if((index<=2&&finalWordPending())||(index<=4&&jitter&&spacedOpening)){
                if(pending[18+index]==null){
                    pending[18+index]=frame;
                    arrived[18+index]=now;
                    high=Math.max(high,18+index);
                    seen=now;
                }
                return;
            }
            if(index<=4||index<15&&high>=18){
                flush(); // New caller. Drain only the old validated tail.
            }else{
                if(index<=last||pending[index]!=null)return;
                pending[index]=frame;
                arrived[index]=now;
                high=Math.max(high,index);
                for(int k=last+1;k<=17;k++)if(pending[k]==null){
                    // Filling an earlier gap can expose a second one.
                    // Bound it by END and the first packet beyond it.
                    if(index<k&&jitter&&spacedOpening&&!secondBurst){
                        long until=tailUntil;
                        for(int j=k+1;j<=17;j++)if(pending[j]!=null)
                            until=Math.min(until,arrived[j]+BURST_MS);
                        deadline=until;
                    }
                    return;
                }
                flush();return;
            }
        }
        if(index>=9&&index<=13)promoteReply();
        if(high>=0){
            // A second, different record in an occupied slot signals a
            // rollover even while we are waiting for an earlier word.
            int position=headerAhead(index,now)?index+18:index;
            P25.Frame occupied=position==last?frames[last]:pending[position];
            if(occupied!=null){
                if(matches(frame,occupied))return;
                flush();
                nextBlock();
            }
        }
        if(high>=0){
            // A delayed copy behind the gap must not force an early flush.
            // Keep identical copies within the same nine-record burst
            // inert. Across bursts, a low slot may start a fresh block.
            boolean sameBurst=index/9==last/9&&high/9==last/9;
            if(index<last&&(last-index<=3||sameBurst)&&matches(frame,frames[index]))return;
            if(index>last){enqueue(frame,index,now);return;}
            if(index<=2)verifyQueuedMarker(now,false);
            if(headerAhead(index,now)){
                enqueue(frame,index+18,now);return;
            }
            flush();
        }
        // A missing suffix of the opening nine can put the first arrival
        // of the next burst more than nine slots ahead. Wait for its
        // neighbors before checking the algorithm marker, even if slot 17
        // beats every other word. Stay inside this block and one deadline.
        boolean split=last>=4&&last<8&&index>=9&&now-seen<=240;
        if(last>=0){
            // Slot numbers repeat every 360 ms. After a large forward gap
            // these can be the next caller's tail with all metadata lost.
            // Nine queued records can arrive together every 180 ms, with
            // the boundary anywhere in the block. Allow 60 ms jitter on
            // that cadence, still less than a missing 360 ms cycle.
            // Repeated slots with different data also expose a rollover
            // when queued packets arrive together. A true duplicate is inert.
            P25.Frame old=frames[index];
            boolean conflict=old!=null&&!matches(frame,old);
            // A delayed copy can follow the whole opening burst even
            // after the gap queue has drained. A different word, a later
            // burst or a repeated header after the window can still roll over.
            if(last<9&&index<last&&now-seen<BURST_MS&&matches(frame,old))return;
            if(!conflict&&(index==last||index==restored&&now-seen<45))return;
            long nominal=20L*(index-last)+100;
            // A nine-record burst may start at any slot. Its last record
            // can arrive first, even across the midpoint of the block.
            // Only a full opening permits extra jitter at the half-block
            // boundary. Stay below a missing 360 ms cycle, and still check
            // source, group and the clear-voice marker before any output.
            long interval=now-seen;
            boolean batch=index>last&&(index-last<=9||split)&&interval>120&&
                    (interval<=240||interval<=320&&completeOpening());
            if(batch)grouped=true;
            // Missing voice alone need not shorten second-burst repair.
            // Measure from openingAt too, as a repaired word advances seen.
            if(index>=9&&last==8&&frames[2]!=null&&frames[3]!=null&&frames[4]!=null&&
                (interval<=240||interval<=320&&completeOpening())&&
                (interval>=BURST_MS||seen-openingAt<BURST_MS&&now-openingAt>=BURST_MS)){
                if(!secondBurst)burstUntil=now+BURST_MS;
                secondBurst=true;
            }
            // A high slot arriving first must not extend an incomplete
            // opening's lifetime via the nominal per-slot timing allowance.
            boolean staleOpening=last>=4&&last<=8&&index>=9&&interval>240&&!completeOpening();
            if(staleOpening||index>=last&&!batch&&interval>nominal){
                dropout();
            }else if(index<=last){
                // A missing opening word has no previous payload to compare.
                // At the next burst cadence it may be the first word of the
                // new block. Queue it until fresh controls confirm the caller.
                boolean fresh=old==null&&index>=5&&index<=8&&last==17&&verified&&
                    grouped&&now-openingAt>=300&&interval>=70;
                if(!conflict&&!fresh&&(index>4||last-index<5&&interval<120))return;
                if(headerAhead(index,now)){
                    enqueue(frame,index+18,now);return;
                }
                // A rejected block cannot hold the new header. Keep its
                // trailing voice from displacing that header after rollover.
                if(!verified&&last>=14&&index<=2)tailUntil=now+BURST_MS;
                nextBlock();
                if(fresh)provisional=index;
            }else if(!split&&index-last>12&&now-seen<120)return;
        }
        if(last<0){
            openingAt=now;
            // The first block waits for slot 14 before any speech is safe
            // to publish. Bound this wait even when metadata never arrives.
            if(index<14&&high<0)sink.opening(IDLE_MS);
        }
        // Two slots normally take 40 ms. Before the clear marker, a
        // shorter jump can use the full reorder window while audio is
        // already held. Keep the tighter threshold for the audible tail.
        if(last>=0&&(index==last+1&&now-seen<10||
                spacedOpening&&index>last+1&&now-seen<(index<=14?40:20)))jitter=true;
        restored=-1;seen=now;
        if(index>=last+2&&(index-last<=9||split)){
            enqueue(frame,index,now);return;
        }
        store(frame,index);
    }
    private static boolean matches(P25.Frame frame,P25.Frame old){
        return old!=null&&old.field==frame.field&&java.util.Arrays.equals(old.voice,frame.voice);
    }
    private void store(P25.Frame frame,int index){
        // Distinguish paced openings from a missing suffix in one batch.
        if(index>=4&&index<=8&&seen-openingAt>=40)spacedOpening=true;
        frames[index]=frame;
        int prior=last;
        last=index;
        if(verified){
            for(int k=prior+1;k<=index;k++)emit(k);
        }else if(index>=14&&prior<14)verify();
    }
}
