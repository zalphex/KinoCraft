// 720p60 helper. Window mode is restricted to the KinoHost child by the parent.
#include <windows.h>
#include <shellapi.h>
#include <d3d11.h>
#include <dxgi.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mferror.h>
#include <codecapi.h>
#include <wmcodecdsp.h>
#include <wrl/client.h>
#include <nvEncodeAPI.h>
#include <algorithm>
#include <cstdint>
#include <vector>
#include <memory>
#include <cstdio>

using Microsoft::WRL::ComPtr;
using Bytes=std::vector<uint8_t>;
constexpr int W=1280,H=720,Pixels=W*H, Raw=Pixels*4, Fps=60, Bitrate=3400000, Peak=5200000, Max=8*28000;
static void check(HRESULT result,int line) {
    if(FAILED(result)){fprintf(stderr,"Media Foundation %08lx at line %d\n",result,line);throw result;}
}
#define OK(a) check((a),__LINE__)
static bool receive(void* dest,DWORD count){
    while(count){
        DWORD n=0;if(!ReadFile(GetStdHandle(STD_INPUT_HANDLE),dest,count,&n,nullptr)||!n)return false;
        dest=static_cast<uint8_t*>(dest)+n; count-=n;
    }
    return true;
}
static void send(const void* data,DWORD count){
    while(count){
        DWORD n=0;if(!WriteFile(GetStdHandle(STD_OUTPUT_HANDLE),data,count,&n,nullptr)||!n)throw E_ABORT;
        data=static_cast<const uint8_t*>(data)+n;count-=n;
    }
}
static void signal(uint8_t v){send(&v,1);}

#include "graphics.hpp"
#include "capture.hpp"
#include "amd.hpp"
#include "intel.hpp"
#include "audio.hpp"
#include <mmsystem.h>
struct Nvidia : Graphics {
    HMODULE library=nullptr;
    NV_ENCODE_API_FUNCTION_LIST api{};
    void* session=nullptr;
    ComPtr<ID3D11Texture2D> texture;
    NV_ENC_REGISTER_RESOURCE resource{};
    NV_ENC_CREATE_BITSTREAM_BUFFER bits{};
    uint64_t count=0;
    static void nv(NVENCSTATUS status,int line){
        if(status!=NV_ENC_SUCCESS){fprintf(stderr,"NVENC error %d at %d\n",status,line);throw E_FAIL;}
    }
#define NV(a) nv((a),__LINE__)
    bool start(bool capture){
        library=LoadLibraryExW(L"nvEncodeAPI64.dll",nullptr,LOAD_LIBRARY_SEARCH_SYSTEM32);
        if(!library)return false;
        auto create=reinterpret_cast<decltype(&NvEncodeAPICreateInstance)>(GetProcAddress(library,"NvEncodeAPICreateInstance"));
        if(!create)return false;
        api.version=NV_ENCODE_API_FUNCTION_LIST_VER;
        NV(create(&api));
        open(0x10de);
        capture=capture&&primary;
        NV_ENC_OPEN_ENCODE_SESSION_EX_PARAMS open{};
        open.version=NV_ENC_OPEN_ENCODE_SESSION_EX_PARAMS_VER;
        open.apiVersion=NVENCAPI_VERSION; open.device=device.Get();open.deviceType=NV_ENC_DEVICE_TYPE_DIRECTX;
        NV(api.nvEncOpenEncodeSessionEx(&open,&session));
        NV_ENC_PRESET_CONFIG preset{};
        preset.version=NV_ENC_PRESET_CONFIG_VER;preset.presetCfg.version=NV_ENC_CONFIG_VER;
        NV(api.nvEncGetEncodePresetConfigEx(session,NV_ENC_CODEC_H264_GUID,NV_ENC_PRESET_P5_GUID,NV_ENC_TUNING_INFO_ULTRA_LOW_LATENCY,&preset));
        auto& cfg=preset.presetCfg;
        cfg.profileGUID=NV_ENC_H264_PROFILE_HIGH_GUID;
        cfg.gopLength=Fps*2;cfg.frameIntervalP=1;
        cfg.rcParams.rateControlMode=NV_ENC_PARAMS_RC_VBR;
        cfg.rcParams.averageBitRate=Bitrate;cfg.rcParams.maxBitRate=Peak;
        cfg.rcParams.vbvBufferSize=Peak/5;cfg.rcParams.vbvInitialDelay=Bitrate/6;
        cfg.rcParams.enableLookahead=0;cfg.rcParams.zeroReorderDelay=1;
        cfg.rcParams.multiPass=NV_ENC_MULTI_PASS_DISABLED;
        auto& h=cfg.encodeCodecConfig.h264Config;
        h.idrPeriod=cfg.gopLength;h.repeatSPSPPS=1;h.outputAUD=1;
        auto& vui=h.h264VUIParameters;
        vui.videoSignalTypePresentFlag=vui.colourDescriptionPresentFlag=1;
        vui.videoFormat=NV_ENC_VUI_VIDEO_FORMAT_UNSPECIFIED;
        vui.colourPrimaries=NV_ENC_VUI_COLOR_PRIMARIES_BT709;
        vui.transferCharacteristics=NV_ENC_VUI_TRANSFER_CHARACTERISTIC_BT709;
        vui.colourMatrix=NV_ENC_VUI_MATRIX_COEFFS_BT709;
        NV_ENC_INITIALIZE_PARAMS p{};
        p.version=NV_ENC_INITIALIZE_PARAMS_VER;p.encodeGUID=NV_ENC_CODEC_H264_GUID;
        p.presetGUID=NV_ENC_PRESET_P5_GUID;p.tuningInfo=NV_ENC_TUNING_INFO_ULTRA_LOW_LATENCY;
        p.encodeWidth=p.darWidth=W;p.encodeHeight=p.darHeight=H;
        p.frameRateNum=Fps;p.frameRateDen=1;p.enablePTD=1;p.encodeConfig=&cfg;
        NV(api.nvEncInitializeEncoder(session,&p));
        D3D11_TEXTURE2D_DESC desc{};
        desc.Width=W;desc.Height=H;desc.MipLevels=desc.ArraySize=desc.SampleDesc.Count=1;
        desc.Format=capture?DXGI_FORMAT_B8G8R8A8_UNORM:DXGI_FORMAT_R8G8B8A8_UNORM;desc.BindFlags=D3D11_BIND_RENDER_TARGET;
        OK(device->CreateTexture2D(&desc,nullptr,&texture));
        resource.version=NV_ENC_REGISTER_RESOURCE_VER;
        resource.width=W;resource.height=H;resource.pitch=W*4;
        resource.resourceType=NV_ENC_INPUT_RESOURCE_TYPE_DIRECTX;
        resource.resourceToRegister=texture.Get();resource.bufferFormat=capture?NV_ENC_BUFFER_FORMAT_ARGB:NV_ENC_BUFFER_FORMAT_ABGR;
        NV(api.nvEncRegisterResource(session,&resource));
        bits.version=NV_ENC_CREATE_BITSTREAM_BUFFER_VER;
        NV(api.nvEncCreateBitstreamBuffer(session,&bits));
        return true;
    }
    Bytes encode(const uint8_t* src,bool key,ID3D11Texture2D* feed){
        if(feed)context->CopyResource(texture.Get(),feed);
        else context->UpdateSubresource(texture.Get(),0,nullptr,src,W*4,Raw);
        NV_ENC_MAP_INPUT_RESOURCE map{};
        map.version=NV_ENC_MAP_INPUT_RESOURCE_VER;map.registeredResource=resource.registeredResource;
        NV(api.nvEncMapInputResource(session,&map));
        NV_ENC_PIC_PARAMS p{};
        p.version=NV_ENC_PIC_PARAMS_VER;p.inputWidth=W;p.inputHeight=H;p.inputPitch=W*4;
        p.inputBuffer=map.mappedResource;p.outputBitstream=bits.bitstreamBuffer;
        p.bufferFmt=map.mappedBufferFmt;p.pictureStruct=NV_ENC_PIC_STRUCT_FRAME;
        p.inputTimeStamp=count++;
        if(key)p.encodePicFlags=NV_ENC_PIC_FLAG_FORCEIDR|NV_ENC_PIC_FLAG_OUTPUT_SPSPPS;
        NV(api.nvEncEncodePicture(session,&p));
        NV_ENC_LOCK_BITSTREAM lock{};
        lock.version=NV_ENC_LOCK_BITSTREAM_VER;lock.outputBitstream=bits.bitstreamBuffer;
        NV(api.nvEncLockBitstream(session,&lock));
        auto data=static_cast<uint8_t*>(lock.bitstreamBufferPtr);
        Bytes frame(data,data+lock.bitstreamSizeInBytes);
        NV(api.nvEncUnlockBitstream(session,bits.bitstreamBuffer));
        NV(api.nvEncUnmapInputResource(session,map.mappedResource));
        return frame;
    }
    ~Nvidia(){
        if(session){
            if(bits.bitstreamBuffer)api.nvEncDestroyBitstreamBuffer(session,bits.bitstreamBuffer);
            if(resource.registeredResource)api.nvEncUnregisterResource(session,resource.registeredResource);
            api.nvEncDestroyEncoder(session);
        }
        if(library)FreeLibrary(library);
    }
};

// BT.601 limited-range NV12 conversions for the system codec.
static uint8_t sat(int v){return uint8_t(std::clamp(v,0,255));}
static void toNV12(const uint8_t* rgba,uint8_t* planar){
    for(int y=0;y<H;y+=2)for(int x=0;x<W;x+=2){
        int i=y*W+x,r=0,g=0,b=0;
        for(int j:{i,i+1,i+W,i+W+1}){
            auto p=rgba+4*j;
            planar[j]=uint8_t(16+((66*p[0]+129*p[1]+25*p[2]+128)>>8));
            r+=p[0];g+=p[1];b+=p[2];
        }
        auto uv=planar+Pixels+y/2*W+x;
        uv[0]=sat(128+((-38*r-74*g+112*b+512)>>10));
        uv[1]=sat(128+((112*r-94*g-18*b+512)>>10));
    }
}
static void fromNV12(const uint8_t* planar,uint8_t* rgba,bool hd){
    for(int y=0;y<H;y+=2)for(int x=0;x<W;x+=2){
        int i=y*W+x;
        auto uv=planar+Pixels+y/2*W+x;
        int u=uv[0]-128,v=uv[1]-128;
        int r=(hd?459:409)*v,g=hd?55*u+136*v:100*u+208*v,b=(hd?541:516)*u;
        for(int j:{i,i+1,i+W,i+W+1}){
            int l=298*(planar[j]-16)+128;
            auto p=rgba+4*j;
            p[0]=sat((l+r)>>8);p[1]=sat((l-g)>>8);
            p[2]=sat((l+b)>>8);p[3]=255;
        }
    }
}

static ComPtr<IMFMediaType> type(bool h264){
    ComPtr<IMFMediaType> t;OK(MFCreateMediaType(&t));
    OK(t->SetGUID(MF_MT_MAJOR_TYPE,MFMediaType_Video));
    OK(t->SetGUID(MF_MT_SUBTYPE,h264?MFVideoFormat_H264:MFVideoFormat_NV12));
    OK(MFSetAttributeSize(t.Get(),MF_MT_FRAME_SIZE,W,H));
    OK(MFSetAttributeRatio(t.Get(),MF_MT_FRAME_RATE,Fps,1));
    OK(MFSetAttributeRatio(t.Get(),MF_MT_PIXEL_ASPECT_RATIO,1,1));
    OK(t->SetUINT32(MF_MT_INTERLACE_MODE,MFVideoInterlace_Progressive));
    if(h264)OK(t->SetUINT32(MF_MT_AVG_BITRATE,Bitrate));
    return t;
}
static ComPtr<IMFSample> sample(DWORD size,DWORD alignment=0){
    ComPtr<IMFSample> s;ComPtr<IMFMediaBuffer> b;
    OK(MFCreateSample(&s));OK(MFCreateAlignedMemoryBuffer(size,alignment,&b));OK(s->AddBuffer(b.Get()));return s;
}
struct MfCodec{
    std::unique_ptr<Graphics> gpu;
    bool encode,hd=false,dxva=false;
    ComPtr<IMFTransform> mft;
    ComPtr<ICodecAPI> controls;
    LONGLONG n=0;
    void param(const GUID& k,UINT v,bool flag=false){
        if(!controls)return;
        VARIANT var={};var.vt=flag?VT_BOOL:VT_UI4;
        if(flag)var.boolVal=v?VARIANT_TRUE:VARIANT_FALSE;else var.ulVal=v;
        controls->SetValue(&k,&var);
    }
    void outputType(){
        for(DWORD i=0;;i++){
            ComPtr<IMFMediaType> out; OK(mft->GetOutputAvailableType(0,i,&out));
            GUID format{};OK(out->GetGUID(MF_MT_SUBTYPE,&format));
            if(format!=MFVideoFormat_NV12)continue;
            UINT w=0,h=0;OK(MFGetAttributeSize(out.Get(),MF_MT_FRAME_SIZE,&w,&h));
            if(w!=W||h!=H||MFGetAttributeUINT32(out.Get(),MF_MT_DEFAULT_STRIDE,W)!=W)throw E_INVALIDARG;
            hd=MFGetAttributeUINT32(out.Get(),MF_MT_YUV_MATRIX,0)==MFVideoTransferMatrix_BT709;
            OK(mft->SetOutputType(0,out.Get(),0));return;
        }
    }
    MfCodec(bool encoder,bool dx=false):encode(encoder){
        OK(CoCreateInstance(encode?CLSID_CMSH264EncoderMFT:CLSID_CMSH264DecoderMFT,nullptr,CLSCTX_INPROC_SERVER,IID_PPV_ARGS(&mft)));
        mft.As(&controls);
        param(CODECAPI_AVLowLatencyMode,1,encode);
        if(!encode){
            if(dx){
                gpu=std::make_unique<Graphics>();gpu->open();
                gpu->attach(mft.Get());
            }
            param(CODECAPI_AVDecNumWorkerThreads,1);
            param(CODECAPI_AVDecVideoMaxCodedWidth,W);
            param(CODECAPI_AVDecVideoMaxCodedHeight,H);
        }
        auto h=type(true);
        if(encode){
            param(CODECAPI_AVEncCommonRateControlMode,eAVEncCommonRateControlMode_PeakConstrainedVBR);
            param(CODECAPI_AVEncCommonMaxBitRate,Peak);
            param(CODECAPI_AVEncCommonMeanBitRate,Bitrate);
            param(CODECAPI_AVEncCommonQualityVsSpeed,75);
            param(CODECAPI_AVEncMPVGOPSize,120);
            param(CODECAPI_AVEncMPVDefaultBPictureCount,0);
            OK(h->SetUINT32(MF_MT_MPEG2_PROFILE,eAVEncH264VProfile_Base));
            OK(mft->SetOutputType(0,h.Get(),0));
            OK(mft->SetInputType(0,type(false).Get(),0));
        }else{
            OK(mft->SetInputType(0,h.Get(),0));
            outputType();
        }
        OK(mft->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING,0));
        OK(mft->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM,0));
    }
    Bytes run(uint8_t* pixels,Bytes& compressed,bool key){
        if(encode&&key)param(CODECAPI_AVEncVideoForceKeyFrame,1);
        const DWORD length=encode?Pixels*3/2:DWORD(compressed.size());
        auto in=sample(length);
        ComPtr<IMFMediaBuffer> buf;OK(in->GetBufferByIndex(0,&buf));
        BYTE* data=nullptr;OK(buf->Lock(&data,nullptr,nullptr));
        if(encode)toNV12(pixels,data);else memcpy(data,compressed.data(),length);
        OK(buf->Unlock());OK(buf->SetCurrentLength(length));
        OK(in->SetSampleTime(n++*10000000/Fps));OK(in->SetSampleDuration(10000000/Fps));
        OK(mft->ProcessInput(0,in.Get(),0));
        Bytes result;
        for(int pass=0;pass<6;pass++){
            MFT_OUTPUT_STREAM_INFO info{};OK(mft->GetOutputStreamInfo(0,&info));
            if(info.cbSize>Raw*2)throw E_INVALIDARG;
            ComPtr<IMFSample> out;
            if(!(info.dwFlags&MFT_OUTPUT_STREAM_PROVIDES_SAMPLES))
                out=sample(std::max<DWORD>(info.cbSize,encode?Max:Pixels*3/2),info.cbAlignment);
            MFT_OUTPUT_DATA_BUFFER output{};output.pSample=out.Get();
            DWORD status=0;
            HRESULT hr=mft->ProcessOutput(0,1,&output,&status);
            if(output.pEvents)output.pEvents->Release();
            if(output.pSample!=out.Get())out.Attach(output.pSample);
            if(hr==MF_E_TRANSFORM_NEED_MORE_INPUT)return result;
            if(!encode&&hr==MF_E_TRANSFORM_STREAM_CHANGE){outputType();continue;}
            OK(hr);
            if(!out)throw E_FAIL;
            if(!encode&&gpu){
                ComPtr<IMFMediaBuffer> b;OK(out->GetBufferByIndex(0,&b));
                ComPtr<IMFDXGIBuffer> dx;
                if(SUCCEEDED(b.As(&dx))){
                    ComPtr<ID3D11Texture2D> tex;UINT slice;
                    OK(dx->GetResource(IID_PPV_ARGS(&tex)));
                    OK(dx->GetSubresourceIndex(&slice));
                    gpu->read(gpu->color(tex.Get(),slice,hd),pixels,false);
                    dxva=true;result.resize(1);continue;
                }
            }
            ComPtr<IMFMediaBuffer> block;OK(out->ConvertToContiguousBuffer(&block));
            DWORD used=0;OK(block->Lock(&data,nullptr,&used));
            if(encode)result.insert(result.end(),data,data+used);
            else if(used==Pixels*3/2){fromNV12(data,pixels,hd);result.resize(1);}
            else throw E_INVALIDARG;
            OK(block->Unlock());
            if(encode&&!(output.dwStatus&MFT_OUTPUT_DATA_BUFFER_INCOMPLETE))return result;
        }
        throw E_FAIL;
    }
};
static void decode(bool hardware,uint8_t* rgba){
    std::unique_ptr<MfCodec> mf;
    if(hardware)try{mf=std::make_unique<MfCodec>(false,true);}catch(HRESULT){}
    if(!mf)mf=std::make_unique<MfCodec>(false);
    signal(mf->gpu?'X':'D');
    Bytes data;
    for(;;){
        DWORD size=0;if(!receive(&size,4))return;
        size=_byteswap_ulong(size);if(size<4||size>Max)throw E_INVALIDARG;
        data.resize(size);if(!receive(data.data(),size))return;
        try{
            auto out=mf->run(rgba,data,false);
            signal(out.empty()?0:mf->dxva?2:1);
        }catch(HRESULT){
            if(!mf->gpu)throw;
            mf=std::make_unique<MfCodec>(false);
            // The first hardware output can be the failure point. Retry the IDR in software.
            bool idr=false;
            for(size_t i=2;i+1<data.size();i++)
                if(data[i-2]==0&&data[i-1]==0&&data[i]==1&&(data[i+1]&31)==5)idr=true;
            signal(!idr||mf->run(rgba,data,false).empty()?0:1);
        }
    }
}

static void process(const wchar_t* mode,uint8_t* rgba,HWND wnd,DWORD pid){
    if(!wcscmp(mode,L"decode")||!wcscmp(mode,L"softdecode")){
        decode(!wcscmp(mode,L"decode"),rgba);return;
    }
    const bool automatic=!wcscmp(mode,L"encode"),local=!wcscmp(mode,L"local");
    std::unique_ptr<Nvidia> nv;
    std::unique_ptr<Radeon> amd;
    std::unique_ptr<Intel> qsv;
    std::unique_ptr<MfCodec> mf;
    Graphics other;
    Graphics* gpu=nullptr;
    if(automatic||!wcscmp(mode,L"nvenc")){
        nv=std::make_unique<Nvidia>();
        try{if(nv->start(wnd!=nullptr))gpu=nv.get();}catch(HRESULT){}
        if(!gpu)nv.reset();
    }
    if(!gpu&&(automatic||!wcscmp(mode,L"amf"))){
        amd=std::make_unique<Radeon>();
        try{if(amd->start())gpu=amd.get();}catch(HRESULT){}
        if(!gpu)amd.reset();
    }
    if(!gpu&&(automatic||!wcscmp(mode,L"qsv"))){
        qsv=std::make_unique<Intel>();
        try{if(qsv->start())gpu=qsv.get();}catch(HRESULT){}
        if(!gpu)qsv.reset();
    }
    if(!gpu&&!local)mf=std::make_unique<MfCodec>(true);
    std::unique_ptr<WindowFeed> feed;
    // On hybrid PCs, cross-adapter WGC can stall both renderers. Acquire on the primary
    // adapter and reuse the local preview only when the codec runs on another device.
    bool split=wnd&&gpu&&!gpu->primary;
    if(wnd){
        if(!gpu||split){other.open();gpu=&other;}
        feed=std::make_unique<WindowFeed>(wnd,pid,gpu->device.Get());
    }
    char backend=local?'L':nv?'N':amd?'A':qsv?'Q':'S';
    signal(split?backend+32:backend);
    Bytes data,previous;
    bool got=false;
    for(;;){
        uint8_t cmd;
        if(!receive(&cmd,1))return;
        bool key=cmd&1,emit=!(cmd&4)&&!local;
        if(feed){
            // 2 requests a fresh surface, 8 uses the last surface after a privacy check or join.
            bool fresh=(cmd&2)&&feed->next((cmd&16)!=0);
            bool changed=false;
            if(fresh){
                changed=!gpu->read(feed->current.Get(),rgba,true)||!got;
                got=true;
            }
            emit=emit&&got&&(changed||key||(cmd&8));
            signal(changed?1:fresh?2:0);
        }else{
            if(!key&&!previous.empty()&&!memcmp(previous.data(),rgba,Raw))emit=false;
            if(emit)previous.assign(rgba,rgba+Raw);
        }
        Bytes packet;
        if(emit){
            auto tex=feed&&!split?feed->current.Get():nullptr;
            if(nv)packet=nv->encode(rgba,key,tex);
            else if(amd)packet=amd->encode(rgba,key,tex);
            else if(qsv)packet=qsv->encode(rgba,key,tex);
            else packet=mf->run(rgba,data,key);
            if(packet.size()>Max)throw E_INVALIDARG;
            if(packet.size()>=4&&!packet[0]&&!packet[1]&&packet[2]==1)packet.insert(packet.begin(),0);
            if(packet.size()>Max)throw E_INVALIDARG;
        }
        DWORD length=_byteswap_ulong(DWORD(packet.size()));
        send(&length,4);send(packet.data(),DWORD(packet.size()));
    }
}
int WINAPI wWinMain(HINSTANCE,HINSTANCE,LPWSTR,int){
    int argc=0;auto args=CommandLineToArgvW(GetCommandLineW(),&argc);
    SetDefaultDllDirectories(LOAD_LIBRARY_SEARCH_SYSTEM32);
    SetErrorMode(SEM_NOGPFAULTERRORBOX|SEM_FAILCRITICALERRORS);
    if(!args||argc<2)return 2;
    if(argc==2&&(!wcscmp(args[1],L"opusenc")||!wcscmp(args[1],L"opusdec"))){
        try{audio(!wcscmp(args[1],L"opusenc"));return 0;}catch(...){return 9;}
    }
    if((argc!=3&&argc!=5)||wcsncmp(args[2],L"Local\\KinoCraft-",16))return 3;
    auto file=OpenFileMappingW(FILE_MAP_WRITE,FALSE,args[2]);if(!file)return 4;
    auto raw=static_cast<uint8_t*>(MapViewOfFile(file,FILE_MAP_WRITE,0,0,Raw));if(!raw)return 5;
    if(FAILED(RoInitialize(RO_INIT_MULTITHREADED))||FAILED(MFStartup(MF_VERSION)))return 6;
    SetProcessDPIAware();
    int status=0;
    timeBeginPeriod(1);
    try{process(args[1],raw,argc==5?(HWND)_wtoi64(args[4]):nullptr,argc==5?_wtoi(args[3]):0);}
    catch(...){status=7;}
    timeEndPeriod(1);
    MFShutdown();RoUninitialize();UnmapViewOfFile(raw);CloseHandle(file);
    return status;
}
