#pragma once
#include <core/Factory.h>
#include <components/VideoEncoderVCE.h>

struct Radeon : Graphics {
    HMODULE library=nullptr;
    amf::AMFContextPtr amfContext;
    amf::AMFComponentPtr encoder;
    uint64_t count=0;
    static void checkAMF(AMF_RESULT result,int line){
        if(result!=AMF_OK){fprintf(stderr,"AMF %d at %d\n",result,line);throw E_FAIL;}
    }
#define AMFCHECK(a) checkAMF(a,__LINE__)
    bool start(){
        library=LoadLibraryExW(L"amfrt64.dll",nullptr,LOAD_LIBRARY_SEARCH_SYSTEM32);
        if(!library)return false;
        auto init=reinterpret_cast<AMFInit_Fn>(GetProcAddress(library,AMF_INIT_FUNCTION_NAME));
        if(!init)return false;
        open(0x1002);
        setup();
        amf::AMFFactory* factory=nullptr;
        AMFCHECK(init(AMF_FULL_VERSION,&factory));
        AMFCHECK(factory->CreateContext(&amfContext));
        AMFCHECK(amfContext->InitDX11(device.Get()));
        AMFCHECK(factory->CreateComponent(amfContext,AMFVideoEncoderVCE_AVC,&encoder));
        AMFCHECK(encoder->SetProperty(AMF_VIDEO_ENCODER_USAGE,(amf_int64)AMF_VIDEO_ENCODER_USAGE_LOW_LATENCY));
        AMFCHECK(encoder->SetProperty(AMF_VIDEO_ENCODER_FRAMESIZE,AMFConstructSize(W,H)));
        AMFCHECK(encoder->SetProperty(AMF_VIDEO_ENCODER_FRAMERATE,AMFConstructRate(Fps,1)));
        AMFCHECK(encoder->SetProperty(AMF_VIDEO_ENCODER_RATE_CONTROL_METHOD,(amf_int64)AMF_VIDEO_ENCODER_RATE_CONTROL_METHOD_PEAK_CONSTRAINED_VBR));
        AMFCHECK(encoder->SetProperty(AMF_VIDEO_ENCODER_PEAK_BITRATE,(amf_int64)Peak));
        AMFCHECK(encoder->SetProperty(AMF_VIDEO_ENCODER_TARGET_BITRATE,(amf_int64)Bitrate));
        encoder->SetProperty(AMF_VIDEO_ENCODER_VBV_BUFFER_SIZE,(amf_int64)Peak/5);
        encoder->SetProperty(AMF_VIDEO_ENCODER_LOWLATENCY_MODE,true);
        encoder->SetProperty(AMF_VIDEO_ENCODER_QUALITY_PRESET,(amf_int64)AMF_VIDEO_ENCODER_QUALITY_PRESET_BALANCED);
        encoder->SetProperty(AMF_VIDEO_ENCODER_PROFILE,(amf_int64)AMF_VIDEO_ENCODER_PROFILE_HIGH);
        encoder->SetProperty(AMF_VIDEO_ENCODER_B_PIC_PATTERN,(amf_int64)0);
        encoder->SetProperty(AMF_VIDEO_ENCODER_RATE_CONTROL_SKIP_FRAME_ENABLE,false);
        encoder->SetProperty(AMF_VIDEO_ENCODER_FILLER_DATA_ENABLE,false);
        encoder->SetProperty(AMF_VIDEO_ENCODER_OUTPUT_COLOR_PROFILE,(amf_int64)AMF_VIDEO_CONVERTER_COLOR_PROFILE_709);
        encoder->SetProperty(AMF_VIDEO_ENCODER_INPUT_COLOR_PROFILE,(amf_int64)AMF_VIDEO_CONVERTER_COLOR_PROFILE_709);
        encoder->SetProperty(AMF_VIDEO_ENCODER_IDR_PERIOD,(amf_int64)Fps*2);
        encoder->SetProperty(AMF_VIDEO_ENCODER_QUERY_TIMEOUT,(amf_int64)12);
        AMFCHECK(encoder->Init(amf::AMF_SURFACE_NV12,W,H));
        return true;
    }
    Bytes encode(const uint8_t* src,bool key,ID3D11Texture2D* feed){
        amf::AMFSurfacePtr surface;
        AMFCHECK(amfContext->CreateSurfaceFromDX11Native(nv12(src,feed,true),&surface,nullptr));
        surface->SetPts(count++*10000000/Fps);
        surface->SetDuration(10000000/Fps);
        surface->SetProperty(AMF_VIDEO_ENCODER_INSERT_AUD,true);
        if(key){
            AMFCHECK(surface->SetProperty(AMF_VIDEO_ENCODER_FORCE_PICTURE_TYPE,(amf_int64)AMF_VIDEO_ENCODER_PICTURE_TYPE_IDR));
            AMFCHECK(surface->SetProperty(AMF_VIDEO_ENCODER_INSERT_SPS,true));
            AMFCHECK(surface->SetProperty(AMF_VIDEO_ENCODER_INSERT_PPS,true));
        }
        AMFCHECK(encoder->SubmitInput(surface));
        auto deadline=GetTickCount64()+1500;
        amf::AMFDataPtr data;
        while(!data){
            AMF_RESULT r=encoder->QueryOutput(&data);
            if(r!=AMF_REPEAT&&r!=AMF_OK)AMFCHECK(r);
            if(!data){
                if(GetTickCount64()>=deadline)throw E_FAIL;
                Sleep(1);
            }
        }
        amf::AMFBufferPtr packet(data);
        if(!packet||packet->GetSize()>Max)throw E_FAIL;
        auto start=static_cast<uint8_t*>(packet->GetNative());
        return Bytes(start,start+packet->GetSize());
    }
    ~Radeon(){
        if(encoder){encoder->Terminate();encoder=nullptr;}
        if(amfContext){amfContext->Terminate();amfContext=nullptr;}
        if(library)FreeLibrary(library);
    }
};
