#pragma once
#include <vpl/mfxdispatcher.h>
#include <vpl/mfxvideo.h>

struct Intel : Graphics {
    mfxLoader loader=nullptr;
    mfxSession session=nullptr;
    mfxVideoParam params{};
    mfxExtCodingOption2 options{};
    mfxExtVideoSignalInfo colors{};
    mfxExtBuffer* ext[2]{&options.Header,&colors.Header};
    mfxU64 count=0;
    static void intel(mfxStatus status){
        if(status<0||status==MFX_WRN_PARTIAL_ACCELERATION)throw E_FAIL;
    }
    void require(const char* field,mfxU32 value){
        auto cfg=MFXCreateConfig(loader);
        if(!cfg)throw E_FAIL;
        mfxVariant v{};v.Type=MFX_VARIANT_TYPE_U32;v.Data.U32=value;
        intel(MFXSetConfigFilterProperty(cfg,reinterpret_cast<const mfxU8*>(field),v));
    }
    bool start(){
        open(0x8086);
        setup();
        loader=MFXLoad();
        if(!loader)return false;
        require("mfxImplDescription.Impl",MFX_IMPL_TYPE_HARDWARE);
        require("mfxImplDescription.VendorID",0x8086);
        require("mfxImplDescription.AccelerationMode",MFX_ACCEL_MODE_VIA_D3D11);
        require("mfxImplDescription.ApiVersion.Version",2u<<16);
        require("mfxImplDescription.mfxEncoderDescription.encoder.CodecID",MFX_CODEC_AVC);
        intel(MFXCreateSession(loader,0,&session));
        intel(MFXVideoCORE_SetHandle(session,MFX_HANDLE_D3D11_DEVICE,device.Get()));
        params.AsyncDepth=1;
        params.IOPattern=MFX_IOPATTERN_IN_VIDEO_MEMORY;
        auto& m=params.mfx;
        m.CodecId=MFX_CODEC_AVC;m.CodecProfile=MFX_PROFILE_AVC_HIGH;
        m.TargetUsage=MFX_TARGETUSAGE_BALANCED;
        m.RateControlMethod=MFX_RATECONTROL_VBR;
        m.TargetKbps=Bitrate/1000;m.MaxKbps=Peak/1000;
        m.BufferSizeInKB=Peak/40000;
        m.GopPicSize=Fps*2;m.GopRefDist=1;m.IdrInterval=0;
        auto& f=m.FrameInfo;
        f.FourCC=MFX_FOURCC_NV12;f.ChromaFormat=MFX_CHROMAFORMAT_YUV420;
        f.PicStruct=MFX_PICSTRUCT_PROGRESSIVE;
        f.Width=f.CropW=W;f.Height=f.CropH=H;
        f.FrameRateExtN=Fps;f.FrameRateExtD=1;
        options.Header={MFX_EXTBUFF_CODING_OPTION2,sizeof(options)};
        options.RepeatPPS=MFX_CODINGOPTION_ON;
        options.BRefType=MFX_B_REF_OFF;
        colors.Header={MFX_EXTBUFF_VIDEO_SIGNAL_INFO,sizeof(colors)};
        colors.VideoFormat=5;colors.ColourDescriptionPresent=1;
        colors.ColourPrimaries=colors.TransferCharacteristics=colors.MatrixCoefficients=1;
        params.NumExtParam=2;params.ExtParam=ext;
        intel(MFXVideoENCODE_Init(session,&params));
        return true;
    }
    Bytes encode(const uint8_t* src,bool key,ID3D11Texture2D* feed){
        struct Guard{
            mfxFrameSurface1* s=nullptr;
            ~Guard(){if(s)s->FrameInterface->Release(s);}
        } guard;
        intel(MFXMemory_GetSurfaceForEncode(session,&guard.s));
        auto s=guard.s;
        mfxHDL handle=nullptr;mfxResourceType kind{};
        intel(s->FrameInterface->GetNativeHandle(s,&handle,&kind));
        if(!handle||kind!=MFX_RESOURCE_DX11_TEXTURE)throw E_FAIL;
        auto dst=static_cast<ID3D11Texture2D*>(handle);
        D3D11_TEXTURE2D_DESC desc{};dst->GetDesc(&desc);
        if(desc.Width<W||desc.Height<H||desc.Format!=DXGI_FORMAT_NV12||desc.ArraySize!=1)throw E_FAIL;
        context->CopySubresourceRegion(dst,0,0,0,0,nv12(src,feed,true),0,nullptr);
        s->Data.TimeStamp=count++*90000/Fps;
        mfxEncodeCtrl ctrl{};
        if(key)ctrl.FrameType=MFX_FRAMETYPE_I|MFX_FRAMETYPE_IDR|MFX_FRAMETYPE_REF;
        Bytes buffer(Max);mfxBitstream bs{};
        bs.Data=buffer.data();bs.MaxLength=Max;
        mfxSyncPoint sync=nullptr;
        for(int tries=0;tries<100;tries++){
            auto sts=MFXVideoENCODE_EncodeFrameAsync(session,&ctrl,s,&bs,&sync);
            if(sts==MFX_WRN_DEVICE_BUSY){Sleep(1);continue;}
            intel(sts);break;
        }
        if(!sync||MFXVideoCORE_SyncOperation(session,sync,350)!=MFX_ERR_NONE||!bs.DataLength||bs.DataLength>Max||bs.DataOffset>Max-bs.DataLength)throw E_FAIL;
        return Bytes(buffer.begin()+bs.DataOffset,buffer.begin()+bs.DataOffset+bs.DataLength);
    }
    ~Intel(){
        if(session){MFXVideoENCODE_Close(session);MFXClose(session);}
        if(loader)MFXUnload(loader);
    }
};
