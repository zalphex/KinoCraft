// Separate WebView2 process. No listening ports, IPC via the parent process pipes only.
using System;
using System.IO;
using System.Text;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Drawing;
using System.Windows.Forms;
using System.Collections.Generic;
using System.Web.Script.Serialization;
using System.Reflection;
using System.Threading.Tasks;
using System.Runtime.InteropServices;
using System.Diagnostics;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

internal sealed class KinoHost : Form {
    readonly WebView2 view = new WebView2();
    readonly JavaScriptSerializer json = new JavaScriptSerializer();
    readonly Stream output = Console.OpenStandardOutput();
    readonly string script;
    readonly Stopwatch clock = Stopwatch.StartNew();
    CoreWebView2 core;
    bool failed,demo,capturing,probing,loaded,control,pause,cinema;
    bool fullscreen,embeddedDocument;
    string expandedWatch;
    bool cast,readingAudio,audioReady,stereoCast;
    long lastCapturedAudio=-10000;
    long lastAudio;
    int audioGeneration;
    int mirrorScroll=-1,cursorX=-1,cursorY=-1;
    string mirrorText="";
    const string ErrorStatus="error\t0\t0\t\t0\t";
    volatile bool closed;
    bool english;
    int pan;
    int gain, personal=20, fps=60;
    bool held;
    int mouseX,mouseY;
    async Task ReleasePointer(){
        if(!held)return;
        held=false;
        await Dev("Input.dispatchMouseEvent",new {type="mouseReleased",x=mouseX,y=mouseY,button="left",buttons=0,clickCount=1});
    }
    long target, start, lastProbe=-1000, lastFrame=-1000, lastCast;
    ulong navigation;
    string requestedWatch,searchPage;
    int watchRetries,openId;
    long watchSince;
    // CDP runs inside WebView2. No remote debugging port or desktop capture.
    CoreWebView2DevToolsProtocolEventReceiver frames;
    bool streaming, changingStream, streamUnavailable, surface;
    double nextFrame;
    char[] encodedFrame=new char[0];
    readonly object pending = new object();
    byte[] pendingFrame, pendingStatus;
    readonly Queue<byte[]> transitions = new Queue<byte[]>();
    readonly Queue<byte[]> audioPackets = new Queue<byte[]>();
    readonly LinkedList<string> inputs = new LinkedList<string>();
    bool dispatching;
    readonly Timer timer = new Timer { Interval=10 };
    readonly string profile = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),"KinoCraft","WebView");
    [DllImport("user32.dll")] static extern bool SetProcessDPIAware();
    [STAThread] static void Main() {
        SetProcessDPIAware();
        Application.SetUnhandledExceptionMode(UnhandledExceptionMode.CatchException);
        Application.ThreadException += (o,e) => Application.Exit();
        Application.EnableVisualStyles();
        using (var app=new KinoHost()) Application.Run(app);
    }
    protected override bool ShowWithoutActivation { get {return true;} }
    static Stream Asset(string name) { return Assembly.GetExecutingAssembly().GetManifestResourceStream(name); }
    KinoHost(){
        using(var reader=new StreamReader(Asset("media.js"))) script=reader.ReadToEnd();
        FormBorderStyle=FormBorderStyle.None;
        StartPosition=FormStartPosition.Manual;
        ShowInTaskbar=false;
        AutoScaleMode=AutoScaleMode.None;
        Location=new Point(-27000,-27000);
        ClientSize=new Size(1280,720);
        view.Dock=DockStyle.Fill;
        Controls.Add(view);
        Shown+=Open;
        FormClosing+=(o,e)=>{
            closed=true;
            lock(pending)System.Threading.Monitor.Pulse(pending);
            timer.Stop();
            if(core!=null)core.IsMuted=true;
        };
    }
    void Send(byte[] data,bool frame=true){
        lock(pending){
            // Never queue a movie behind a slow decoder. The next frame supersedes the last.
            if(frame) pendingFrame=data;
            else pendingStatus=data;
            System.Threading.Monitor.Pulse(pending);
        }
    }
    void Info(string text){
        if(!text.StartsWith("fullscreen\t",StringComparison.Ordinal) &&
           !text.StartsWith("control\t",StringComparison.Ordinal) &&
           !text.StartsWith("opened\t",StringComparison.Ordinal)){Send(Encoding.UTF8.GetBytes(text),false);return;}
        // A rapid enter/leave must survive the next status report or JPEG.
        lock(pending){
            transitions.Enqueue(Encoding.UTF8.GetBytes(text));
            System.Threading.Monitor.Pulse(pending);
        }
    }
    static bool IsYouTube(Uri url){
        return url.Host=="youtube.com" || url.Host.EndsWith(".youtube.com",StringComparison.Ordinal);
    }
    static string WatchKey(string source){
        Uri url;
        if(!Uri.TryCreate(source,UriKind.Absolute,out url) || !IsYouTube(url))return null;
        if(url.AbsolutePath=="/watch")
            return url.Query.TrimStart('?').Split('&').FirstOrDefault(p=>p.StartsWith("v=",StringComparison.Ordinal));
        return url.AbsolutePath.StartsWith("/shorts/",StringComparison.Ordinal) ||
               url.AbsolutePath.StartsWith("/live/",StringComparison.Ordinal) ||
               url.AbsolutePath.StartsWith("/embed/",StringComparison.Ordinal) ? url.AbsolutePath : null;
    }
    void SetFullscreen(bool value){
        if(fullscreen==value)return;
        fullscreen=value;
        expandedWatch=value?WatchKey(core.Source):null;
        lastProbe=-1000;
        Info(value?"fullscreen\t1":"fullscreen\t0");
    }
    void WritePackets(){
        try {
            while(true){
                byte[] data;
                lock(pending){
                    while(!closed && pendingFrame==null && pendingStatus==null && transitions.Count==0 && audioPackets.Count==0)
                        System.Threading.Monitor.Wait(pending);
                    if(transitions.Count>0)data=transitions.Dequeue();
                    else if(pendingStatus!=null){data=pendingStatus;pendingStatus=null;}
                    else if(closed) return;
                    else if(audioPackets.Count>0)data=audioPackets.Dequeue();
                    else {data=pendingFrame;pendingFrame=null;}
                }
                var header=BitConverter.GetBytes(System.Net.IPAddress.HostToNetworkOrder(data.Length));
                output.Write(header,0,4);output.Write(data,0,data.Length);output.Flush();
            }
        }catch(IOException){
            try{if(!closed)BeginInvoke((Action)Close);}catch(InvalidOperationException){}
        }
    }
    // Validate the URL on every redirect and every subresource as well as on open.
    // Numeric addresses, local suffixes and nonstandard ports are never accepted.
    static bool Allowed(string url){
        Uri u;
        if(String.IsNullOrEmpty(url)||url.Length>65536||url.Contains("\\")||
           !url.StartsWith("https://",StringComparison.OrdinalIgnoreCase)||
           !Uri.TryCreate(url,UriKind.Absolute,out u)||u.Scheme!="https"||!u.IsDefaultPort||
           u.UserInfo.Length!=0||u.IsLoopback||u.HostNameType!=UriHostNameType.Dns)return false;
        string host=u.IdnHost.TrimEnd('.');
        int end=host.LastIndexOf('.');
        if(end<=0 || host.Length>253 || host.Contains(".."))return false;
        string suffix=host.Substring(end+1).ToLowerInvariant();
        if(suffix.Length<2||!suffix.All(c=>c>='a'&&c<='z'))return false;
        switch(suffix){
            case "localhost":case "local":case "internal":case "lan":case "home":case "invalid":
            case "test":case "onion":case "arpa":case "example":case "corp":return false;
        }
        return true;
    }
    static bool PublicAddress(IPAddress address){
        if(address.IsIPv4MappedToIPv6)address=address.MapToIPv4();
        byte[] b=address.GetAddressBytes();
        if(b.Length==16){
            // Global unicast only. Exclude transition and documentation ranges.
            if((b[0]&0xe0)!=0x20 || (b[0]==0x20 && b[1]==2) ||
               (b[0]==0x3f && b[1]==0xff && b[2]<16))return false;
            return !(b[0]==0x20 && b[1]==1 && (b[2]<2 || (b[2]==13 && b[3]==184)));
        }
        return b.Length==4 && b[0]>0 && b[0]<224 && b[0]!=10 && b[0]!=127 &&
            !(b[0]==100 && b[1]>=64 && b[1]<=127) &&
            !(b[0]==169 && b[1]==254) && !(b[0]==172 && b[1]>=16 && b[1]<=31) &&
            !(b[0]==192 && (b[1]==168 || (b[1]==0 && (b[2]==0||b[2]==2)) || (b[1]==88 && b[2]==99))) &&
            !(b[0]==198 && (b[1]==18 || b[1]==19 || (b[1]==51 && b[2]==100))) &&
            !(b[0]==203 && b[1]==0 && b[2]==113);
    }
    readonly Dictionary<string,Tuple<long,Task<bool>>> hosts = new Dictionary<string,Tuple<long,Task<bool>>>(StringComparer.OrdinalIgnoreCase);
    // StealthSurf's sing-tun assigns synthetic DNS pairs even for public sites. Recognize
    // its active interface and paired allocation, never raw benchmark IPs or arbitrary ULA.
    static readonly byte[] tunnel=TunnelNetwork();
    static byte[] TunnelNetwork(){
        try {
            foreach(var nic in NetworkInterface.GetAllNetworkInterfaces()){
                if(nic.OperationalStatus!=OperationalStatus.Up ||
                   !nic.Name.StartsWith("StealthSurf-",StringComparison.OrdinalIgnoreCase) ||
                   !nic.Description.StartsWith("sing-tun",StringComparison.OrdinalIgnoreCase))continue;
                foreach(var unicast in nic.GetIPProperties().UnicastAddresses){
                    var b=unicast.Address.GetAddressBytes();
                    if(b.Length==4 && b[0]==198 && (b[1]==18 || b[1]==19))return b;
                }
            }
        }catch(NetworkInformationException){}
        return null;
    }
    static bool TunnelPair(IPAddress[] addresses){
        if(tunnel==null || addresses.Length!=2)return false;
        var a=addresses[0].GetAddressBytes();var b=addresses[1].GetAddressBytes();
        if(a.Length==16){var tmp=a;a=b;b=tmp;}
        return a.Length==4 && b.Length==16 && a[0]==198 && a[1]==tunnel[1] &&
            (a[2]>>4)==(tunnel[2]>>4) && a[2]!=tunnel[2] &&
            b[0]==253 && b.Skip(6).Take(8).All(v=>v==0) && b[14]<16;
    }
    static async Task<bool> Resolve(string host){
        try {
            var lookup=Dns.GetHostAddressesAsync(host);
            if(await Task.WhenAny(lookup,Task.Delay(5000))!=lookup)return false;
            IPAddress[] addresses=await lookup;
            return addresses.Length>0 && (addresses.All(PublicAddress) || TunnelPair(addresses));
        }catch(Exception){return false;}
    }
    Task<bool> PublicHost(string host){
        Tuple<long,Task<bool>> cached;
        long now=clock.ElapsedMilliseconds;
        if(hosts.TryGetValue(host,out cached) && now<cached.Item1)return cached.Item2;
        if(hosts.Count>=512)hosts.Clear();
        var lookup=Resolve(host);
        hosts[host]=Tuple.Create(now+15000,lookup);
        return lookup;
    }
    async void FilterResource(object sender,CoreWebView2WebResourceRequestedEventArgs e){
        string url=e.Request.Uri;
        if(url=="about:blank" || url.StartsWith("data:",StringComparison.OrdinalIgnoreCase) ||
           url.StartsWith("blob:",StringComparison.OrdinalIgnoreCase))return;
        using(var deferral=e.GetDeferral()){
            try{
                if(Allowed(url) && await PublicHost(new Uri(url).IdnHost))return;
                if(!closed)e.Response=core.Environment.CreateWebResourceResponse(null,403,"Forbidden","Content-Length: 0\r\nCache-Control: no-store");
            }catch(Exception){
                if(!closed)core.Stop();
            }
        }
    }
    async void Open(object sender,EventArgs args){
        var senderTask=Task.Run((Action)WritePackets);
        try {
            var env=await CoreWebView2Environment.CreateAsync(null,profile,
                new CoreWebView2EnvironmentOptions("--autoplay-policy=no-user-gesture-required --disable-backgrounding-occluded-windows --disable-renderer-backgrounding --disable-features=CalculateNativeWinOcclusion --force-device-scale-factor=1"));
            var opt=env.CreateCoreWebView2ControllerOptions();
            opt.IsInPrivateModeEnabled=true;
            await view.EnsureCoreWebView2Async(env,opt);
            core=view.CoreWebView2;
            core.IsMuted=true;
            var settings=core.Settings;
            settings.AreHostObjectsAllowed=false;
            settings.IsWebMessageEnabled=false;
            settings.AreDefaultScriptDialogsEnabled=false;
            settings.AreDefaultContextMenusEnabled=false;
            settings.AreDevToolsEnabled=false;
            settings.IsGeneralAutofillEnabled=false;
            settings.IsPasswordAutosaveEnabled=false;
            settings.AreBrowserAcceleratorKeysEnabled=false;
            settings.IsPinchZoomEnabled=false;
            core.AddWebResourceRequestedFilter("*",CoreWebView2WebResourceContext.All,
                CoreWebView2WebResourceRequestSourceKinds.All);
            core.WebResourceRequested+=FilterResource;
            // Fullscreen is confined to the WebView viewport. Never resize or show the OS form.
            core.ContainsFullScreenElementChanged+=(o,e)=>{
                if(!closed)SetFullscreen(core.ContainsFullScreenElement);
            };
            // YouTube replaces the watch page without a new document. Expanding
            // search results or a previous video must never enlarge the next video.
            core.SourceChanged+=(o,e)=>{
                if(!closed && fullscreen && !core.ContainsFullScreenElement && WatchKey(core.Source)!=expandedWatch)
                    SetFullscreen(false);
            };
            core.NavigationStarting+=(o,e)=>{
                bool local=embeddedDocument && e.Uri.StartsWith("data:text/html;",StringComparison.OrdinalIgnoreCase);
                // An earlier HTTPS NavigationStarting may arrive after open demo was queued.
                // Only consume the one-off allowance on the matching embedded navigation.
                if(local)embeddedDocument=false;
                if(!local && e.Uri!="about:blank" && !Allowed(e.Uri)){ e.Cancel=true;return; }
                if(loaded)SetFullscreen(false);
                if(searchPage!=null && SearchDocument(e.Uri)!=searchPage)searchPage=null;
                StopAudio();
                navigation=e.NavigationId;
                failed=false;loaded=false;
            };
            core.NavigationCompleted+=async (o,e)=>{
                // A redirected or replaced navigation can finish after the next one has begun.
                if(e.NavigationId!=navigation)return;
                // Chromium hands off a successful media response to its own media
                // document and aborts the top-level request. Verify the DOM first.
                if(!e.IsSuccess && e.WebErrorStatus==CoreWebView2WebErrorStatus.ConnectionAborted &&
                   e.HttpStatusCode>=200 && e.HttpStatusCode<300 && Allowed(core.Source)){
                    ulong id=e.NavigationId;
                    string media=null;
                    try{media=await core.ExecuteScriptAsync(
                        "/^(video|audio)\\//i.test(document.contentType) && !!document.querySelector('video,audio')");}
                    catch(Exception){}
                    if(closed||id!=navigation)return;
                    if(media=="true"){loaded=true;failed=false;lastProbe=-1000;return;}
                }
                loaded=true;
                failed=!e.IsSuccess && e.WebErrorStatus!=CoreWebView2WebErrorStatus.OperationCanceled;
                if(failed){StopAudio();Info(ErrorStatus);}
            };
            core.ContentLoading+=(o,e)=>{if(e.NavigationId==navigation)loaded=true;};
            core.NewWindowRequested+=(o,e)=>{
                e.Handled=true;
                string link=e.Uri;
                if(e.IsUserInitiated && Allowed(link))
                    BeginInvoke((Action)(()=>{if(!closed)core.Navigate(link);}));
            };
            core.PermissionRequested+=(o,e)=>{e.State=CoreWebView2PermissionState.Deny;};
            core.DownloadStarting+=(o,e)=>{e.Cancel=true;e.Handled=true;};
            core.BasicAuthenticationRequested+=(o,e)=>{e.Cancel=true;};
            core.LaunchingExternalUriScheme+=(o,e)=>{e.Cancel=true;};
            core.ProcessFailed+=(o,e)=>{StopAudio();Info(ErrorStatus);};
            await core.CallDevToolsProtocolMethodAsync("Page.setInterceptFileChooserDialog","{\"enabled\":true}");
            // The browser is intentionally off screen and must never take focus from Minecraft.
            try { await Dev("Emulation.setFocusEmulationEnabled",new {enabled=true}); }catch(Exception){}
            try {
                frames=core.GetDevToolsProtocolEventReceiver("Page.screencastFrame");
                frames.DevToolsProtocolEventReceived+=CastFrame;
            }catch(Exception){streamUnavailable=true;}
            timer.Tick+=Tick;
            timer.Start();
            await Task.Run((Action)ReadLines);
        }catch(Exception e){ Info("fail\t"+e.GetType().Name+" "+e.HResult); }
        if(!closed)Close();
        await senderTask;
    }
    void ReadLines(){
        using(var input=new StreamReader(Console.OpenStandardInput(),Encoding.UTF8)){
            string line;
            while(!closed && (line=input.ReadLine())!=null){
                if(line=="quit")break;
                string msg=line;
                BeginInvoke((Action)(()=>Enqueue(msg)));
            }
        }
    }
    static string Decode(string s){return Encoding.UTF8.GetString(Convert.FromBase64String(s));}
    async Task Dev(string method,object args){await core.CallDevToolsProtocolMethodAsync(method,json.Serialize(args));}
    async Task Fullscreen(bool expand){
        SetFullscreen(expand);
        if(!expand && loaded && core.ContainsFullScreenElement)
            await core.ExecuteScriptAsync("if(document.fullscreenElement)document.exitFullscreen().catch(()=>{});");
    }
    static string SearchDocument(string source){
        const string theme="themeRefresh=1";
        if(source==null||!source.StartsWith("https://www.youtube.com/",StringComparison.Ordinal))return null;
        if(source.EndsWith("?"+theme,StringComparison.Ordinal)||source.EndsWith("&"+theme,StringComparison.Ordinal))
            return source.Substring(0,source.Length-theme.Length-1);
        return source;
    }
    async Task<bool> IsPlayerToggle(int x,int y){
        // Off-screen WebView2 can reject requestFullscreen even for a genuine button click.
        // Only handle the real player toggle. No assumptions about language, layout or zoom.
        Uri url;
        if(!Uri.TryCreate(core.Source,UriKind.Absolute,out url) || !IsYouTube(url))return false;
        string source=core.Source, page=SearchDocument(source);
        string query=@"(()=>{
            const el=document.elementFromPoint("+x+","+y+@");
            if(!el||el===document.documentElement||el===document.body||el.closest('[id*=masthead-skeleton]'))return 'pending';
            if(el.closest('#movie_player .ytp-fullscreen-button:not(:disabled)'))return 'full';
            const player=el.closest('#movie_player');
            if(player && !player.matches('.ad-showing,.ad-interrupting')){
                if(el.closest('.ytp-play-button:not(:disabled),.html5-video-container video'))return 'toggle';
                if(el.closest('.ytp-mute-button:not(:disabled)'))return 'mute';
            }
            if(el.closest('yt-searchbox input[name=search_query],ytd-searchbox input[name=search_query],#masthead input[name=search_query]'))return 'search';
            return '';
        })()";
        string hit=await core.ExecuteScriptAsync(query);
        // A watch page can display frames before the masthead is interactive.
        // Re-test the actual point while YouTube replaces its loading skeleton.
        // Only a verified search box may receive a delayed click.
        if(page!=null && y<72 && (hit=="\"pending\""||hit=="null"||hit=="\"search\"")){
            for(int i=0;i<50;i++){
                if(closed||SearchDocument(core.Source)!=page)return true;
                if(hit=="\"search\"" && loaded)break;
                await Task.Delay(45);
                if(closed)return true;
                hit=loaded?await core.ExecuteScriptAsync(query):"null";
            }
            if(hit!="\"search\""||!loaded||SearchDocument(core.Source)!=page)return true;
            searchPage=page;
            return false;
        }
        if(closed||source!=core.Source)return true;
        if(hit=="\"full\""){await Fullscreen(!fullscreen);return true;}
        if(control && (hit=="\"toggle\""||hit=="\"mute\"")){
            Info("control\t"+openId+"\t"+(hit=="\"toggle\""?"toggle":"mute"));
            return true;
        }
        if(hit=="\"search\"")searchPage=page;
        return false;
    }
    // The masthead may be replaced after takeover. Recover only the same public
    // search field clicked by the player. Never send text into a different form.
    async Task<bool> FocusSearch(){
        if(searchPage==null)return true;
        for(int i=0;i<45;i++){
            if(closed||searchPage==null||SearchDocument(core.Source)!=searchPage)return false;
            if(!loaded){await Task.Delay(45);continue;}
            string focused=await core.ExecuteScriptAsync(@"(()=>{
                if(location.origin!=='https://www.youtube.com')return false;
                const box=document.querySelector('yt-searchbox input[name=search_query],ytd-searchbox input[name=search_query],#masthead input[name=search_query]');
                if(!box||!box.getClientRects().length||!['search','text'].includes(box.type))return false;
                const r=box.getBoundingClientRect();
                if(!r.width||!r.height||getComputedStyle(box).visibility==='hidden')return false;
                if(document.activeElement!==box)box.focus({preventScroll:true});
                return document.activeElement===box;
            })()");
            if(focused=="true"&&loaded)return !closed&&searchPage!=null&&SearchDocument(core.Source)==searchPage;
            await Task.Delay(35);
        }
        return false;
    }
    // A click is a pair of messages. Finish releasing the mouse before inserting text.
    async void Enqueue(string msg){
        if(closed)return;
        // Keep only the newest consecutive motion. Never coalesce across a
        // click, keystroke or wheel event, and never replay stale motion.
        if(msg.StartsWith("move ",StringComparison.Ordinal) && inputs.Last!=null &&
           inputs.Last.Value.StartsWith("move ",StringComparison.Ordinal)){
            inputs.Last.Value=msg;
            return;
        }
        if(inputs.Count>=128)return;
        inputs.AddLast(msg);
        if(dispatching)return;
        dispatching=true;
        try{
            while(!closed && inputs.Count>0){
                string next=inputs.First.Value;
                inputs.RemoveFirst();
                await MessageFromGame(next);
            }
        }
        finally{dispatching=false;}
    }
    async Task MessageFromGame(string msg){
        if(closed)return;
        try{
            string[] p=msg.Split(' ');
            switch(p[0]){
                case "window":
                    lock(pending){
                        transitions.Enqueue(Encoding.ASCII.GetBytes("window\t"+Handle.ToInt64()));
                        System.Threading.Monitor.Pulse(pending);
                    }
                    break;
                case "surface":
                    surface=p[1]=="1";
                    if(!surface){lastFrame=-1000;nextFrame=0;}
                    break;
                case "size":
                    int width=1280;
                    ClientSize=new Size(width,width*9/16);nextFrame=0;break;
                case "open":
                    await ReleasePointer();
                    string url=Decode(p[1]);
                    if(url!="demo" && !Allowed(url)){Info(ErrorStatus);break;}
                    SetFullscreen(false);
                    mirrorScroll=cursorX=cursorY=-1;mirrorText="";
                    loaded=false;failed=false;control=false;pause=false;searchPage=null;
                    navigation=0;
                    requestedWatch=WatchKey(url)==null?null:url;
                    watchSince=clock.ElapsedMilliseconds;watchRetries=0;
                    openId=p.Length>3?int.Parse(p[3]):0;
                    lock(pending){pendingStatus=null;pendingFrame=null;}
                    if(openId>0)Info("opened\t"+openId);
                    cinema=p[2]=="1";
                    embeddedDocument=demo=url=="demo"; if(demo){
                        using(var data=Asset("demo.mp4"))
                        using(var mem=new MemoryStream()){
                            data.CopyTo(mem);
                            core.NavigateToString("<body style='background:black;margin:0'><video style='width:100%;height:100%' autoplay playsinline src='data:video/mp4;base64,"+Convert.ToBase64String(mem.ToArray())+"'></video>");
                        }
                    } else core.Navigate(url);
                    break;
                case "cinema":
                    cinema=p[1]=="1";lastProbe=-1000;
                    break;
                case "language":english=p[1]=="en";break;
                case "pan":
                    pan=Math.Max(-1000,Math.Min(1000,int.Parse(p[1])));
                    await core.ExecuteScriptAsync("(()=>{const b=document.__kinocraftWeb?.balance;if(b)b.pan.pan.setTargetAtTime("+pan+"/1000,b.ctx.currentTime,.018)})()");
                    break;
                case "cast":
                    if(cast!=(p[1]!="0")||stereoCast!=(p[1]=="2")){
                        cast=p[1]!="0";
                        stereoCast=p[1]=="2";
                        lastCapturedAudio=-10000;
                        core.IsMuted=gain==0;
                        lastProbe=-1000;
                        if(!cast)StopAudio();
                    }
                    break;
                case "mirror":
                    if(p.Length!=5 || p[4].Length>1400)return;
                    mirrorScroll=Math.Max(-1,Math.Min(10000,int.Parse(p[1])));
                    cursorX=Math.Max(-1,Math.Min(9999,int.Parse(p[2])));
                    cursorY=Math.Max(-1,Math.Min(9999,int.Parse(p[3])));
                    mirrorText=p[4]=="-"?"":Decode(p[4]);
                    if(mirrorText.Length>256)mirrorText=mirrorText.Substring(0,256);
                    break;
                case "sync":
                    control=p[1]=="1";pause=p[2]=="1";target=long.Parse(p[3]);start=clock.ElapsedMilliseconds;
                    gain=Math.Max(0,Math.Min(100,int.Parse(p[4])));
                    personal=p.Length>6?Math.Max(0,Math.Min(100,int.Parse(p[6]))):gain;
                    core.IsMuted=gain==0 || (stereoCast && clock.ElapsedMilliseconds-lastCapturedAudio<500);
                    int requested=Math.Max(2,Math.Min(60,int.Parse(p[5])));
                    if(fps!=requested){fps=requested;nextFrame=0;}
                    break;
                case "back": if(core.CanGoBack)core.GoBack();break;
                case "reload": core.Reload();break;
                case "fullscreen":await Fullscreen(p[1]=="1");break;
                case "text":
                    if(await FocusSearch())await Dev("Input.insertText",new {text=Decode(p[1])});
                    break;
                case "key":
                    int k=int.Parse(p[1]);
                    if(!await FocusSearch())break;
                    if(k==9||k==13||k==27)searchPage=null;
                    int mods=p.Length>2?(int.Parse(p[2])&10):0;
                    string key=k==8?"Backspace":k==13?"Enter":k==46?"Delete":k==9?"Tab":k==37?"ArrowLeft":
                        k==38?"ArrowUp":k==39?"ArrowRight":k==40?"ArrowDown":k==36?"Home":k==35?"End":
                        k==33?"PageUp":k==34?"PageDown":k>=65&&k<=90?((char)(k+32)).ToString():"Escape";
                    string code=key.Length==1?"Key"+(char)k:key;
                    if(k==65&&(mods&2)!=0){
                        await core.ExecuteScriptAsync("(()=>{const e=document.activeElement;if(e&&typeof e.select==='function')e.select();else document.execCommand('selectAll')})()");
                        break;
                    }
                    await Dev("Input.dispatchKeyEvent",new {type=k==13?"keyDown":"rawKeyDown",windowsVirtualKeyCode=k,key=key,code=code,modifiers=mods,text=k==13?"\r":""});
                    await Dev("Input.dispatchKeyEvent",new {type="keyUp",windowsVirtualKeyCode=k,key=key,code=code,modifiers=mods});break;
                case "up":await ReleasePointer();break;
                case "leave":
                    await ReleasePointer();
                    cursorX=cursorY=-1;
                    if(loaded){
                        await Dev("Input.dispatchMouseEvent",new {type="mouseMoved",x=-1,y=-1});
                        await core.ExecuteScriptAsync("document.__kinocraftWeb?.hidePointer?.()");
                    }
                    break;
                case "move":case "click":case "down":case "wheel":
                    int x=int.Parse(p[1])*view.Width/10000, y=int.Parse(p[2])*view.Height/10000;
                    if(p[0]=="wheel")await Dev("Input.dispatchMouseEvent",new {type="mouseWheel",x=x,y=y,deltaX=0,deltaY=int.Parse(p[3])});
                    else if(p[0]=="move"){
                        mouseX=x;mouseY=y;
                        await Dev("Input.dispatchMouseEvent",new {type="mouseMoved",x=x,y=y,button=held?"left":"none",buttons=held?1:0});
                    }
                    else{
                        await ReleasePointer();
                        searchPage=null;
                        if(await IsPlayerToggle(x,y))break;
                        await Dev("Input.dispatchMouseEvent",new {type="mousePressed",x=x,y=y,button="left",buttons=1,clickCount=1});
                        held=true;mouseX=x;mouseY=y;
                        if(p[0]=="click"||searchPage!=null)await ReleasePointer();
                        if(searchPage!=null)await FocusSearch();
                    }break;
            }
        }catch(Exception){if(!closed)Info(ErrorStatus);}
    }
    void Tick(object sender,EventArgs args){
        if(!loaded||closed)return;
        long now=clock.ElapsedMilliseconds;
        if(!probing && now-lastProbe>=200){lastProbe=now;Probe(now);}
        if(cast && audioReady && !readingAudio && now-lastAudio>=24){lastAudio=now;ReadAudio();}
        bool wantStream=!surface && fps>4 && !streamUnavailable;
        if(!changingStream && streaming!=wantStream)ChangeStream(wantStream);
        if(surface)return;
        // A static page may produce no CDP events. Keep a low-rate watchdog and keep probing.
        int interval=streaming?1000:1000/fps;
        if(!capturing && now-lastFrame>=interval){lastFrame=now;Frame();}
    }
    void StopAudio(){
        audioReady=false;
        audioGeneration++;
        lock(pending)audioPackets.Clear();
    }
    async void ReadAudio(){
        readingAudio=true;
        try {
            int generation=audioGeneration;
            string value=await core.ExecuteScriptAsync("document.__kinocraftWeb?.audio?.queue?.shift() || ''");
            if(closed || !cast || !loaded || generation!=audioGeneration || value.Length<6 || value.Length>16002)return;
            byte[] data=Convert.FromBase64String(json.Deserialize<string>(value));
            if(data.Length<2 || data.Length>12000 || (data.Length&1)!=0)return;
            if(stereoCast){
                if(data.Length!=8192)return;
                lastCapturedAudio=clock.ElapsedMilliseconds;
                if(!core.IsMuted)core.IsMuted=true;
            }
            byte[] packet=new byte[data.Length+4];
            packet[0]=80;packet[1]=67;packet[2]=(byte)(stereoCast?83:77);packet[3]=33; // PCS! stereo / PCM! mono
            Buffer.BlockCopy(data,0,packet,4,data.Length);
            lock(pending){
                if(audioPackets.Count>=7)audioPackets.Dequeue();
                audioPackets.Enqueue(packet);
                System.Threading.Monitor.Pulse(pending);
            }
        }catch(Exception){}finally{readingAudio=false;}
    }
    async void ChangeStream(bool enable){
        changingStream=true;
        streaming=enable;
        nextFrame=0;
        try{
            if(enable){
                lastCast=clock.ElapsedMilliseconds;
                await Dev("Page.startScreencast",new {format="jpeg",quality=86,maxWidth=1280,maxHeight=720,everyNthFrame=1});
            }else{
                await core.CallDevToolsProtocolMethodAsync("Page.stopScreencast","{}");
            }
        }catch(Exception){streamUnavailable=true;streaming=false;}
        finally{changingStream=false;}
    }
    // WebView2 emits compact JSON. Parse only the two CDP fields we need to avoid
    // deserializing metadata and allocating a second copy of every discarded JPEG.
    async void CastFrame(object sender,CoreWebView2DevToolsProtocolEventReceivedEventArgs e){
        if(closed)return;
        try {
            string packet=e.ParameterObjectAsJson;
            int at=packet.IndexOf("\"sessionId\":",StringComparison.Ordinal);
            if(at<0)throw new FormatException();
            at+=12;
            int end=at;
            while(end<packet.Length && Char.IsDigit(packet[end]))end++;
            int session=int.Parse(packet.Substring(at,end-at));
            var ack=core.CallDevToolsProtocolMethodAsync("Page.screencastFrameAck","{\"sessionId\":"+session+"}");
            double now=clock.Elapsed.TotalMilliseconds;
            lastCast=(long)now;
            if(streaming && loaded && now+.5>=nextFrame){
                double interval=1000.0/fps;
                nextFrame=Math.Max(nextFrame+interval,now+interval*.25);
                int begin=packet.IndexOf("\"data\":\"",StringComparison.Ordinal);
                if(begin<0)throw new FormatException();
                begin+=8;
                int count=packet.IndexOf('"',begin)-begin;
                if(count>0 && count<=6600000){
                    if(count>encodedFrame.Length)encodedFrame=new char[(count+32767)&~32767];
                    packet.CopyTo(begin,encodedFrame,0,count);
                    Send(Convert.FromBase64CharArray(encodedFrame,0,count));
                    lastFrame=(long)now;
                }
            }
            await ack;
        }catch(Exception){streamUnavailable=true;}
    }
    async void Probe(long now){
        probing=true;
        try{
            if(failed){ Info(ErrorStatus);return; }
            ulong page=navigation;
            int generation=audioGeneration;
            var input=new {english=english,pan=pan/1000.0,control=control,pause=pause,target=target+(pause?0:now-start),gain=gain/100.0,personal=personal,
                cinema=cinema,width=view.Width,fullscreen=fullscreen,demo=demo,cast=cast,stereo=stereoCast,castId=generation,
                scroll=mirrorScroll,x=cursorX,y=cursorY,search=mirrorText};
            string result=await core.ExecuteScriptAsync("("+script+")("+json.Serialize(input)+")");
            if(!loaded||page!=navigation||result.Length>8192)return;
            var fields=json.Deserialize<object[]>(result);
            if(fields!=null && fields.Length==7){
                int volume;
                if(Int32.TryParse(Convert.ToString(fields[6]),out volume)&&volume>=0&&volume<=100)
                    Info("control\t"+openId+"\tvolume="+volume);
                Array.Resize(ref fields,6);
            }
            if(fields!=null && fields.Length==6){
                string state=fields[0] as string;
                if(requestedWatch!=null){
                    string actual=fields[3] as string;
                    if(WatchKey(actual)==WatchKey(requestedWatch)){
                        if(state=="ok"||state=="ad"||state=="end")requestedWatch=null;
                    }else if(actual=="https://www.youtube.com/"||actual=="https://www.youtube.com/?themeRefresh=1"){
                        // The first theme reload can commit over an explicit watch request.
                        // Do not publish that stale homepage as a navigation by the driver.
                        if(now-watchSince>900){
                            if(watchRetries++>=2){failed=true;Info(ErrorStatus);return;}
                            watchSince=now;loaded=false;core.Navigate(requestedWatch);
                        }
                        return;
                    }
                }
                if(generation==audioGeneration){
                    if(cast && (state=="ok" || state=="buffer" || state=="ad"))audioReady=true;
                    else if(audioReady)StopAudio();
                }
                Uri current;
                string search=fields[5] as string;
                fields[5]=!String.IsNullOrEmpty(search) && search.Length<=256 &&
                    Uri.TryCreate(core.Source,UriKind.Absolute,out current) && current.Host=="www.youtube.com" &&
                    current.Scheme=="https" && current.IsDefaultPort ?
                    Convert.ToBase64String(Encoding.UTF8.GetBytes(search)):"";
                // Some WebView2 builds accept Page.startScreencast but emit no events.
                // Fall back only when a moving video is expected, not for paused or static pages.
                if(streaming && now-lastCast>2000 && (state=="ad" || (!pause && state=="ok")))
                    streamUnavailable=true;
                Info(String.Join("\t",fields.Select(i=>Convert.ToString(i).Replace("\t","").Replace("\n","").Replace("\r",""))));
            }
        }catch(Exception){}finally{probing=false;}
    }
    async void Frame(){
        capturing=true;
        try{
            using(var buf=new MemoryStream()){
                await core.CapturePreviewAsync(CoreWebView2CapturePreviewImageFormat.Jpeg,buf);
                if(buf.Length>0)Send(buf.ToArray());
            }
        }catch(Exception){}finally{capturing=false;}
    }
}

