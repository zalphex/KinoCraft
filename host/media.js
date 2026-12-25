// Called from the WebView UI thread. Values come from a JSON-serialized argument.
function kino(c) {
    const state = document.__kinocraftWeb || (document.__kinocraftWeb={});
    // Capture only the active HTML media track before local player/browser attenuation.
    // No microphone, tab, desktop or system audio permissions are needed.
    function stopAudio(){
        const a=state.audio;
        state.audio=null;
        if(!a)return;
        a.queue.length=0;
        if(a.processor){a.processor.onaudioprocess=null;a.processor.disconnect();}
        a.source?.disconnect();
        a.stream?.getTracks().forEach(t=>t.stop());
        a.ctx?.close().catch(()=>{});
    }
    function routeAudio(v){
        const a=state.audio;
        if(!c.cast || !v || !v.captureStream){stopAudio();return;}
        if(a && a.id===c.castId && a.element===v && a.src===v.currentSrc && a.track?.readyState==='live')return;
        stopAudio();
        if(v.readyState<2 || performance.now()-(state.attempt??-2000)<500)return;
        state.attempt=performance.now();
        const active=state.audio={id:c.castId,element:v,src:v.currentSrc,queue:[]};
        try {
            active.stream=v.captureStream();
            active.stream.getVideoTracks().forEach(t=>t.stop());
            active.track=active.stream.getAudioTracks()[0];
            if(!active.track){stopAudio();return;}
            const lanes=c.stereo?2:1, frames=c.stereo?2048:1024;
            const ctx=active.ctx=new AudioContext({sampleRate:c.stereo?48000:24000});
            active.source=ctx.createMediaStreamSource(new MediaStream([active.track]));
            const node=active.processor=ctx.createScriptProcessor(frames,lanes,1);
            const raw=new ArrayBuffer(frames*lanes*2), pcm=new DataView(raw), bytes=new Uint8Array(raw);
            node.onaudioprocess=e=>{
                if(v.paused || v.ended || v.seeking || state.audio!==active)return;
                const input=e.inputBuffer.getChannelData(0);
                const right=lanes===2?e.inputBuffer.getChannelData(1):input;
                for(let i=0;i<frames;i++){
                    pcm.setInt16(i*2*lanes,Math.max(-32768,Math.min(32767,Math.round(input[i]*32768))),true);
                    if(lanes===2)pcm.setInt16(i*4+2,Math.max(-32768,Math.min(32767,Math.round(right[i]*32768))),true);
                }
                if(active.queue.length>=7)active.queue.shift();
                active.queue.push(btoa(String.fromCharCode(...bytes)));
            };
            // The processor writes no output samples. During a shared stream Java schedules the local full-rate stereo track.
            active.source.connect(node);
            node.connect(ctx.destination);
            ctx.resume().catch(()=>{});
        }catch {stopAudio();}
    }
    // Fail closed on credential and payment UI. Inspect metadata only, never field contents.
    const privateRoute = value => {
        let u;
        try { u=new URL(value,location.href); } catch { return false; }
        if (/(^|\.)(accounts?|payments?|auth|idp|signin|login|checkout|wallet|paypal|stripe|bank|secure)\./i.test(u.hostname)) return true;
        const path=u.pathname+u.hash;
        return /(^|[\/#._-])(login|log[-_]?in|sign[-_]?in|signup|register|auth(?:orize|entication)?|oauth2?|sso|password|passkey|challenge|verification|2fa|mfa|checkout|payments?|pay|billing|wallet|banking|reset[-_]?password)([\/#.?&_-]|$)/i.test(path) ||
            /(?:[?&#])(access_token|id_token|token|password|code|sessionid|authorization|client_secret)=/i.test(u.search+u.hash);
    };
    const sensitive = (doc,depth=0) => {
        if(privateRoute(doc.location.href))return true;
        for(const node of doc.querySelectorAll('input,textarea,iframe,[contenteditable="true"]')){
            if(node!==doc.activeElement){
                if(node.type==='hidden')continue;
                const r=node.getBoundingClientRect();
                if(!r.width || !r.height || r.right<0 || r.bottom<0 || r.left>=doc.defaultView.innerWidth ||
                   r.top>=doc.defaultView.innerHeight || doc.defaultView.getComputedStyle(node).visibility==='hidden')continue;
            }
            if(node.tagName==='IFRAME'){
                if(privateRoute(node.src)||/stripe|payment|credit.?card/i.test(node.name))return true;
                if(depth<2 && node.contentDocument && sensitive(node.contentDocument,depth+1))return true;
                continue;
            }
            if(node.type==='password')return true;
            const metadata=['name','id','autocomplete','placeholder','aria-label'].map(k=>node.getAttribute(k)||'').join(' ');
            if(/pass(word|code|wd)|one[-_ ]?time[-_ ]?(code|password)|\botp\b|\b[2m]fa\b|\bpin\b|verification.?code|sms.?code|\bcc-|credit.?card|card.?number|card.?exp|card.?holder|\b(cvv|cvc|iban)\b|пароль|смс.?код|код (из|подтверждения)|номер карты|одноразовый код/i.test(metadata))return true;
        }
        return false;
    };
    try { if(sensitive(document)){stopAudio();return ["private",0,0,"",0,""];} }
    catch { stopAudio();return ["private",0,0,"",0,""]; }
    const yt = /(^|\.)youtube(?:-nocookie)?\.com$/.test(location.hostname);
    const watch = yt && ((location.pathname==='/watch' && new URLSearchParams(location.search).has('v')) ||
        /^\/(?:shorts|embed|live)\/[a-zA-Z0-9_-]+/.test(location.pathname));
    const native = !!document.fullscreenElement;
    const player = watch && (document.querySelector('ytd-watch-flexy #movie_player') || document.getElementById('movie_player'));
    const number = x => Number.isFinite(x) ? Math.round(x*1000) : 0;
    const link = location.protocol === "https:" ? location.href.slice(0,1024) : "";

    // The only public edit field is the YouTube masthead search box. Never mirror forms.
    const youtubeSearch = location.origin==='https://www.youtube.com' &&
        document.querySelector('yt-searchbox input[name="search_query"],ytd-searchbox input[name="search_query"],#masthead input[name="search_query"]');
    const box = youtubeSearch && ['text','search'].includes(youtubeSearch.type) ? youtubeSearch : null;
    const search = box && box===document.activeElement ? box.value.slice(0,256) : '';
    const root = document.scrollingElement || document.documentElement;
    const limit = Math.max(0,root.scrollHeight-root.clientHeight);
    if (c.scroll < 0) state.lastScroll=null;
    else if (limit>0 && (state.lastScroll!==c.scroll || state.path!==link)) {
        const y = Math.round(limit*c.scroll/10000);
        if(Math.abs(y-root.scrollTop)>1)window.scrollTo({top:y,behavior:'instant'});
        state.lastScroll=c.scroll;
        state.path=link;
    }
    const scroll = limit ? Math.max(0,Math.min(10000,Math.round(root.scrollTop*10000/limit))) : 0;
    let volumeChange=-1;
    const result = (status,pos=0,duration=0) => [status,pos,duration,link].concat(scroll,search,volumeChange);

    function layer(key,show,style) {
        let node=state[key];
        if(!show){ if(node){node.remove();state[key]=null;} return null; }
        if(!node || !node.isConnected) {
            node=document.createElement('div');
            node.setAttribute('aria-hidden','true');
            node.style.cssText='all:initial;position:fixed;z-index:2147483647;pointer-events:none!important;user-select:none;'+style;

            state[key]=node;
        }
        // A simulated YouTube fullscreen player is in the browser's top layer.
        const parent=document.fullscreenElement || state.bigPlayer || document.documentElement;
        if(node.parentNode!==parent)parent.append(node);
        return node;
    }
    // The operator uses Minecraft's native pointer. A small ring marks the
    // same hit point for viewers, using the actual event rather than a poll.
    function showPointer(x,y){
        const marker=layer('pointer',true,
            'left:-8px;top:-8px;width:12px;height:12px;border:2px solid #66ffdf;border-radius:50%;box-shadow:0 0 0 1px #03222c,inset 0 0 0 1px #03222c;background:radial-gradient(circle,#66ffdf 1px,transparent 2px)');
        marker.style.transform='translate3d('+x+'px,'+y+'px,0)';
        state.pointerAt=performance.now();
    }
    if(!state.hidePointer){
        state.hidePointer=()=>{layer('pointer',false);};
        const move=e=>{
            if(!e.isTrusted)return;
            if(e.clientX<0||e.clientY<0)return state.hidePointer();
            showPointer(e.clientX,e.clientY);
        };
        for(const name of ['pointermove','pointerdown','wheel'])
            window.addEventListener(name,move,{capture:true,passive:true});
    }
    if(c.x>=0 && c.y>=0){
        state.mirrored=true;
        showPointer(c.x*innerWidth/10000,c.y*innerHeight/10000);
    }else if(state.mirrored){
        state.mirrored=false;
        state.hidePointer();
    }else if(state.pointer && performance.now()-state.pointerAt>1600 &&
            !document.activeElement?.matches('input,textarea,[contenteditable="true"]')){
        state.hidePointer();
    }
    const pointer=state.pointer;
    // Show an inert overlay only. No value assignment, input events, submission or clicks.
    const rect = box && box.getBoundingClientRect();
    const label = layer('label',!!(rect && rect.width && c.search && !watch),
        'display:block;border-radius:4px;padding:0 6px;overflow:hidden;text-overflow:ellipsis;white-space:pre;background:#13212c;color:#c6fff7;font:16px Segoe UI,sans-serif;box-sizing:border-box');
    if(label){
        label.style.left=rect.left+'px';label.style.top=rect.top+'px';
        label.style.width=rect.width+'px';label.style.lineHeight=rect.height+'px';
        if(label.textContent!==c.search)label.textContent=c.search;
    }

    // Ordinary HTML5 sites often have decorative clips or autoplay previews. Remember
    // the actual user choice and distinguish it from page background motion.
    if(!yt && !state.listening){
        state.listening=true;
        document.addEventListener('pointerdown',e=>{
            if(!e.isTrusted)return;
            state.action=performance.now();
            if(e.target instanceof HTMLMediaElement)state.chosen=e.target;
        },true);
        document.addEventListener('play',e=>{
            if(e.target instanceof HTMLMediaElement && performance.now()-(state.action??-5000)<2000)
                state.chosen=e.target;
        },true);
    }
    const ad = !!player && (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting'));
    function selectedMedia(){
        if(player){
            // Some ad breaks use a second video while leaving the film paused in the DOM.
            if(ad){
                for(const v of player.querySelectorAll('video'))if(!v.paused && !v.ended)return v;
            }
            return player.querySelector('video.html5-main-video') || player.querySelector('video');
        }
        if(yt)return null;
        const media=document.querySelectorAll('video,audio');
        if(!media.length)return null;
        if(c.demo || document.contentType.startsWith('video/') || document.contentType.startsWith('audio/'))return media[0];
        if(state.chosen?.isConnected)return state.chosen;
        let best=null,area=0;
        for(const m of media){
            const r=m.getBoundingClientRect();
            if(r.width<80 || r.height<20)continue;
            const size=r.width*r.height;
            if(size<=area)continue;
            if(!m.controls && (m.loop || m.muted || m.defaultMuted || m.autoplay))continue;
            if((m.muted || m.defaultMuted) && (m.loop || m.duration<15))continue;
            if(!c.cinema && !c.fullscreen && (m.paused || (!m.controls && m.currentTime===0)))continue;
            area=size;best=m;
        }
        if(best && !best.paused)state.chosen=best;
        return best;
    }
    const media=selectedMedia();
    // The test clip supplies a synced audio pulse. Draw a live 720p motion test
    // using the media clock so that pauses and seeks also stop or move the dial.
    if(c.demo && media && !state.dial){
        const canvas=state.dial=document.createElement("canvas");
        canvas.width=1280;canvas.height=720;
        canvas.style.cssText="position:fixed;inset:0;width:100%;height:100%;z-index:2147483645;pointer-events:none";
        document.body.append(canvas);
        const g=canvas.getContext("2d",{alpha:false});
        const mint="#69e4c8",warm="#ff936a",paper="#f2f8ff";
        const text=(x,y,s,font,col)=>{g.fillStyle=col;g.font=font;g.fillText(s,x,y);};
        const pad=n=>String(n).padStart(2,"0");
        const fill=(x,y,w,h,c)=>{g.fillStyle=c;g.fillRect(x,y,w,h);};
        let shown=-1;
        function draw(){
            if(!canvas.isConnected)return;
            requestAnimationFrame(draw);
            const t=media.currentTime||0,frame=Math.floor(t*60);
            if(frame===shown)return;
            shown=frame;
            fill(0,0,1280,720,"#0e1e32");
            for(let i=0;i<3;i++)fill(82+30*i,72,17,35,[warm,"#ffd077",mint][i]);
            text(190,105,"KINOCRAFT","700 37px Segoe UI",paper);
            text(980,104,"720p   /   60 FPS","600 28px Segoe UI",mint);
            fill(82,154,1116,2,"#2b425b");
            text(82,270,c.english?"VIDEO AND AUDIO TEST":"ПРОВЕРКА ВИДЕО И ЗВУКА","600 26px Segoe UI","#91aeca");
            text(72,403,pad(Math.floor(t/60))+":"+pad(Math.floor(t)%60)+"."+String(Math.floor(1000*t)%1000).padStart(3,"0"),"700 112px Consolas",paper);
            text(83,495,(c.english?"FRAME   ":"КАДР   ")+pad(frame%60)+"   /   60","600 29px Consolas",mint);
            const cx=1000,cy=370;
            for(let i=0;i<60;i++){
                const a=i*Math.PI/30-Math.PI/2;
                g.strokeStyle=i===frame%60?paper:i<frame%60?mint:"#34536b";
                g.lineWidth=i%5?5:9;
                g.beginPath();g.moveTo(cx+144*Math.cos(a),cy+144*Math.sin(a));
                const r=i%5?160:175;g.lineTo(cx+r*Math.cos(a),cy+r*Math.sin(a));g.stroke();
            }
            const a=(t%1)*Math.PI*2-Math.PI/2;
            g.fillStyle=warm;g.beginPath();g.arc(cx+114*Math.cos(a),cy+114*Math.sin(a),11,0,Math.PI*2);g.fill();
            g.fillStyle=t%1<.14?mint:"#223c52";g.beginPath();g.arc(cx,cy,67,0,Math.PI*2);g.fill();
            fill(82,600,1116,9,"#34536b");fill(82,600,1116*t/90,9,mint);
            text(82,658,c.english?"A tone at the start of each second":"Сигнал в начале каждой секунды","27px Segoe UI","#a5bfd8");
            text(1102,658,"01:30","29px Consolas","#a5bfd8");
        }
        draw();
    }
    routeAudio(media);
    // Keep the local, full-rate browser output separate from the unpanned cast.
    // Cross-origin elements without CORS must never be attached to a Web Audio node.
    function spatial(v) {
        if (!v || !v.currentSrc || !v.readyState) return;
        const sources=state.spatialSources ??= new WeakMap();
        let entry=sources.get(v);
        if (!entry) {
            if (!v.currentSrc.startsWith('data:') && new URL(v.currentSrc,location.href).origin!==location.origin && !v.crossOrigin) return;
            const ctx=state.outputContext ??= new AudioContext();
            const pan=ctx.createStereoPanner();
            const source=ctx.createMediaElementSource(v);
            source.connect(pan).connect(ctx.destination);
            sources.set(v,entry={ctx,pan});
        }
        state.balance=entry;
        if(entry.ctx.state==='suspended')entry.ctx.resume().catch(()=>{});
        entry.pan.pan.setTargetAtTime(c.pan||0,entry.ctx.currentTime,.018);
    }
    try { spatial(media); } catch {}
    // Sharing a movie controls playback and track selection only. Leave YouTube's
    // normal layout, scroll position and theater switch entirely to the site.
    const fallback = c.fullscreen && !native && media?.tagName==='VIDEO';
    const target = fallback ? (yt ? player : media) : null;
    if (state.viewport && state.viewport.target!==target) {
        const {target:old,style,popped}=state.viewport;
        if(popped){
            if(old.matches(':popover-open'))old.hidePopover();
            old.removeAttribute('popover');
        }
        old.removeAttribute('data-kinocraft-large');
        style.remove();
        state.viewport=null;
        state.bigPlayer=null;
        if(pointer) (document.fullscreenElement || document.documentElement).append(pointer);
        window.dispatchEvent(new Event('resize'));
    }
    if (target && !state.viewport) {
        const style=document.createElement('style');
        style.setAttribute('data-kinocraft-viewport','');
        style.textContent=`
            html,body{overflow:hidden!important}
            [data-kinocraft-large]{position:fixed!important;inset:0!important;z-index:2147483640!important;width:100vw!important;height:100vh!important;max-width:none!important;max-height:none!important;margin:0!important;background:black!important;object-fit:contain!important}
        `;
        if(player)style.textContent+=`
            #movie_player[data-kinocraft-large]{padding:0!important;border:none!important;border-radius:0!important;box-sizing:border-box!important}
            #movie_player[data-kinocraft-large] .html5-video-container{width:100%!important;height:100%!important}
            #movie_player[data-kinocraft-large] video{object-fit:contain!important;inset:0!important;width:100%!important;height:100%!important}
            #movie_player[data-kinocraft-large] .ytp-size-button{display:none!important}
        `;
        target.setAttribute('data-kinocraft-large','');
        document.head.append(style);
        const view=state.viewport={style,target,popped:false};
        if(player){
            // Preserve the actual player, captions and controls in their DOM location.
            // A top-layer element escapes the theater container's stacking context.
            if(player.showPopover && !player.hasAttribute('popover')){
                player.setAttribute('popover','manual');
                try {player.showPopover();view.popped=player.matches(':popover-open');}catch {}
                if(!view.popped)player.removeAttribute('popover');
            }
            state.bigPlayer=player;
            if(pointer)player.append(pointer);
        }
        window.dispatchEvent(new Event('resize'));
    }
    // Only a gesture at this player may edit the stored personal level. Keep
    // distance, walls, the Minecraft mixer and site autoplay defaults out of it.
    if(!state.volumeInput){
        state.volumeInput=e=>{
            if(!e.isTrusted || (e.type==='pointermove'&&!e.buttons))return;
            state.volumeGesture=performance.now();
        };
        for(const name of ['pointerdown','pointermove','pointerup','wheel','keydown'])
            window.addEventListener(name,state.volumeInput,{capture:true,passive:true});
    }
    if(media && !ad && (c.control||c.cinema)){
        const nativeVolume=Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype,'volume');
        const read=()=>nativeVolume.get.call(media);
        let a=state.level;
        const fresh=!a||a.v!==media||a.link!==link;
        if(fresh){
            a=state.level={v:media,link,actual:read(),muted:media.muted,last:-1,until:0};
        }
        const now=performance.now();
        const actual=read();
        const moved=Math.abs(actual-a.actual)>.003;
        const gesture=now-(state.volumeGesture??-2000)<650;
        if(!fresh && gesture && (moved||media.muted!==a.muted)){
            let value=Math.round(actual*100);
            if(media.muted&&!moved)value=0;
            else if(!media.muted&&a.muted&&!moved)value=a.previous||20;
            if(value!==c.personal || now<a.until){
                volumeChange=value;
                a.pending=value;a.until=now+800;
            }
        }
        if(a.pending===c.personal)a.until=0;
        const desired=now<a.until?a.pending:c.personal;
        if(desired>0)a.previous=desired;
        if(player && typeof player.setVolume==='function' &&
             (fresh||a.last!==c.personal||Math.abs(player.getVolume?.()-desired)>1)){
            try{player.setVolume(desired);}catch{}
        }
        // Keep custom player controls on the personal scale. The media engine
        // receives the attenuated gain; captureStream taps the original track.
        const effective=now<a.until?desired/100*(c.personal?Math.min(1,c.gain*100/c.personal):0):c.gain;
        if(Math.abs(read()-effective)>.003)nativeVolume.set.call(media,effective);
        if(media.muted!==(desired===0))media.muted=desired===0;
        a.actual=read();a.muted=media.muted;a.last=c.personal;
    }
    if (ad) {
        if(media && Math.abs(media.volume-c.gain)>0.006)media.volume=c.gain;
        return result("ad");
    }
    if (!media) {
        if(watch && document.querySelector('#movie_player.ytp-error'))return result("error");
        return result(watch || location.hostname==='youtu.be' || document.readyState==='loading' ? "loading" : "page");
    }
    const v = media;
    if (v.error || (player && player.classList.contains('ytp-error'))) return result("error");
    if (watch && v.readyState>=1 && !c.control && !c.pause) {
        // Kick a newly selected watch page once, without resuming a deliberate user pause.
        const id=new URLSearchParams(location.search).get('v') || location.pathname;
        if(v.kinoOpened!==id){
            v.kinoOpened=id;
            if(v.paused && !v.ended)v.play().catch(()=>{});
        }
    }
    // Prefer the 720p variant when the player exposes one. A video can have a lower native frame rate.
    if(c.cinema && player && v.readyState>=1 && typeof player.setPlaybackQualityRange==="function") {
        try {
            if(v.kinoQuality!==v.currentSrc && (player.getAvailableQualityLevels?.() || []).includes("hd720")) {
                player.setPlaybackQualityRange("hd720","hd720");
                v.kinoQuality=v.currentSrc;
            }
        } catch(e) { /* Optional, controlled by the website. */ }
    }
    const duration = number(v.duration);
    const pos = number(v.currentTime);
    if (!c.control&&!c.cinema&&Math.abs(v.volume-c.gain)>0.006) v.volume=c.gain;
    if (!c.control) return result(v.ended?"end":v.readyState>=2?"ok":"loading",pos,duration);
    // The local WebView can be muted while other players still hear the cast.

    const wanted = duration>0 ? Math.min(duration,c.target) : c.target;
    const drift = wanted-pos;
    const now = performance.now();
    const atEnd = duration>0 && wanted>=duration-60;
    if (c.pause || atEnd) {
        if(!v.paused) v.pause();
    }
    if (v.readyState>=1 && duration>0 && !v.seeking &&
        Math.abs(drift) > (c.pause ? 100 : 650) && now-(v.kinoSeek||-5000)>1150) {
        v.kinoSeek=now;
        v.currentTime=wanted*0.001;
    }
    if (!c.pause && !atEnd && v.paused && now-(v.kinoPlay||-5000)>750) {
        v.kinoPlay=now;
        v.play().catch(()=>{});
    }
    const rate = !c.pause && Math.abs(drift)>95 && Math.abs(drift)<650 ?
        (1+Math.sign(drift)*0.04) : 1;
    if(Math.abs(v.playbackRate-rate)>0.001) v.playbackRate=rate;
    const status = atEnd ? "end" : v.readyState<1 ? "loading" :
        v.seeking || v.readyState<(c.pause?3:2) || (!c.pause && v.paused) ? "buffer" : "ok";
    return result(status,pos,duration);
}


