#pragma once
#include <d3d11_4.h>
#include <dxgi1_3.h>
#include <immintrin.h>
#include <d3dcompiler.h>

struct Graphics {
    ComPtr<ID3D11Device> device;
    ComPtr<ID3D11DeviceContext> context;
    ComPtr<ID3D11VideoDevice> video;
    ComPtr<ID3D11VideoContext> processing;
    ComPtr<ID3D11VideoProcessorEnumerator> catalog;
    ComPtr<ID3D11VideoProcessor> processor;
    ComPtr<ID3D11Texture2D> staging,input,converted;
    ComPtr<IMFDXGIDeviceManager> manager;
    bool primary=false;
    void open(UINT vendor=0){
        ComPtr<IDXGIFactory1> factory;
        OK(CreateDXGIFactory1(IID_PPV_ARGS(&factory)));
        for(UINT i=0;;i++){
            ComPtr<IDXGIAdapter1> adapter;
            OK(factory->EnumAdapters1(i,&adapter));
            DXGI_ADAPTER_DESC1 desc{};adapter->GetDesc1(&desc);
            if((desc.Flags&DXGI_ADAPTER_FLAG_SOFTWARE)||(vendor&&vendor!=desc.VendorId))continue;
            if(FAILED(D3D11CreateDevice(adapter.Get(),D3D_DRIVER_TYPE_UNKNOWN,nullptr,
                D3D11_CREATE_DEVICE_BGRA_SUPPORT|D3D11_CREATE_DEVICE_VIDEO_SUPPORT,
                nullptr,0,D3D11_SDK_VERSION,&device,nullptr,&context)))continue;
            primary=i==0;
            ComPtr<ID3D11Multithread> mt;
            if(SUCCEEDED(context.As(&mt)))mt->SetMultithreadProtected(TRUE);
            return;
        }
    }
    void attach(IMFTransform* transform){
        ComPtr<IMFAttributes> attrs;
        OK(transform->GetAttributes(&attrs));
        if(!MFGetAttributeUINT32(attrs.Get(),MF_SA_D3D11_AWARE,FALSE))throw E_FAIL;
        UINT token;
        OK(MFCreateDXGIDeviceManager(&token,&manager));
        OK(manager->ResetDevice(device.Get(),token));
        OK(transform->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER,reinterpret_cast<ULONG_PTR>(manager.Get())));
    }
    ComPtr<ID3D11Texture2D> make(DXGI_FORMAT format,UINT flags){
        D3D11_TEXTURE2D_DESC d{};
        d.Width=W;d.Height=H;d.SampleDesc.Count=d.MipLevels=d.ArraySize=1;
        d.Format=format;d.BindFlags=flags;
        if(!flags){d.Usage=D3D11_USAGE_STAGING;d.CPUAccessFlags=D3D11_CPU_ACCESS_READ;}
        ComPtr<ID3D11Texture2D> result;OK(device->CreateTexture2D(&d,nullptr,&result));return result;
    }
    void setup(){
        OK(device.As(&video));OK(context.As(&processing));
        D3D11_VIDEO_PROCESSOR_CONTENT_DESC settings{};
        settings.InputFrameFormat=D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE;
        settings.InputFrameRate=settings.OutputFrameRate={Fps,1};
        settings.InputWidth=settings.OutputWidth=W;settings.InputHeight=settings.OutputHeight=H;
        settings.Usage=D3D11_VIDEO_USAGE_PLAYBACK_NORMAL;
        OK(video->CreateVideoProcessorEnumerator(&settings,&catalog));
        OK(video->CreateVideoProcessor(catalog.Get(),0,&processor));
        processing->VideoProcessorSetStreamAutoProcessingMode(processor.Get(),0,FALSE);
        processing->VideoProcessorSetStreamFrameFormat(processor.Get(),0,D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE);
        RECT rect{0,0,W,H};
        processing->VideoProcessorSetStreamSourceRect(processor.Get(),0,TRUE,&rect);
        processing->VideoProcessorSetStreamDestRect(processor.Get(),0,TRUE,&rect);
        processing->VideoProcessorSetOutputTargetRect(processor.Get(),TRUE,&rect);
    }
    // Reconstruct chroma on the same 2x2 grid as the software decoder. This bypasses
    // display-driver sharpening, range expansion, and chroma smoothing on fine text.
    ComPtr<ID3D11ComputeShader> conversion;
    ComPtr<ID3D11ShaderResourceView> yview,uvview;
    ComPtr<ID3D11UnorderedAccessView> dest;
    bool shaderHD=false;
    ID3D11Texture2D* color(ID3D11Texture2D* src,UINT slice,bool hd){
        D3D11_TEXTURE2D_DESC d{};src->GetDesc(&d);
        if(d.Width<W||d.Height<H||slice>=d.ArraySize||d.MipLevels!=1||d.Format!=DXGI_FORMAT_NV12)throw E_INVALIDARG;
        if(!input){
            input=make(DXGI_FORMAT_NV12,D3D11_BIND_SHADER_RESOURCE);
            converted=make(DXGI_FORMAT_R8G8B8A8_UNORM,D3D11_BIND_UNORDERED_ACCESS);
            D3D11_SHADER_RESOURCE_VIEW_DESC v{};
            v.ViewDimension=D3D11_SRV_DIMENSION_TEXTURE2D;v.Texture2D.MipLevels=1;
            v.Format=DXGI_FORMAT_R8_UNORM;
            OK(device->CreateShaderResourceView(input.Get(),&v,&yview));
            v.Format=DXGI_FORMAT_R8G8_UNORM;
            OK(device->CreateShaderResourceView(input.Get(),&v,&uvview));
            OK(device->CreateUnorderedAccessView(converted.Get(),nullptr,&dest));
        }
        if(!conversion||shaderHD!=hd){
            constexpr char shader[]=R"hlsl(
                Texture2D<float> luma : register(t0);
                Texture2D<float2> chroma : register(t1);
                RWTexture2D<unorm float4> outputImage : register(u0);
                [numthreads(16,16,1)]
                void main(uint3 pos:SV_DispatchThreadID){
                    int y=round(luma[pos.xy]*255);
                    int2 uv=round(chroma[pos.xy/2]*255)-128;
                    int3 c=HD?int3(459*uv.y,-55*uv.x-136*uv.y,541*uv.x)
                             :int3(409*uv.y,-100*uv.x-208*uv.y,516*uv.x);
                    c=(298*(y-16)+128+c)>>8;
                    outputImage[pos.xy]=float4(saturate(c/255.0),1);
                }
            )hlsl";
            D3D_SHADER_MACRO macros[]={{"HD",hd?"1":"0"},{nullptr,nullptr}};
            ComPtr<ID3DBlob> code,errors;
            OK(D3DCompile(shader,sizeof(shader)-1,nullptr,macros,nullptr,"main","cs_5_0",D3DCOMPILE_OPTIMIZATION_LEVEL3,0,&code,&errors));
            OK(device->CreateComputeShader(code->GetBufferPointer(),code->GetBufferSize(),nullptr,&conversion));
            shaderHD=hd;
        }
        D3D11_BOX box{0,0,0,W,H,1};
        context->CopySubresourceRegion(input.Get(),0,0,0,0,src,slice,&box);
        ID3D11ShaderResourceView* srv[]={yview.Get(),uvview.Get()};
        context->CSSetShader(conversion.Get(),nullptr,0);
        context->CSSetShaderResources(0,2,srv);
        context->CSSetUnorderedAccessViews(0,1,dest.GetAddressOf(),nullptr);
        context->Dispatch(W/16,H/16,1);
        ID3D11ShaderResourceView* empty[2]{};
        ID3D11UnorderedAccessView* clear=nullptr;
        context->CSSetShaderResources(0,2,empty);
        context->CSSetUnorderedAccessViews(0,1,&clear,nullptr);
        context->CSSetShader(nullptr,nullptr,0);
        return converted.Get();
    }
    // Convert browser BGRA to studio-range NV12 for AMF and Quick Sync.
    ID3D11Texture2D* convert(ID3D11Texture2D* src,UINT slice,bool hd){
        if(!processor)setup();
        D3D11_TEXTURE2D_DESC d{};src->GetDesc(&d);
        if(d.Width<W||d.Height<H||slice>=d.ArraySize||d.MipLevels!=1)throw E_INVALIDARG;
        if(!converted)converted=make(DXGI_FORMAT_NV12,D3D11_BIND_RENDER_TARGET);
        D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC v{};
        v.ViewDimension=D3D11_VPIV_DIMENSION_TEXTURE2D;v.Texture2D.ArraySlice=slice;
        ComPtr<ID3D11VideoProcessorInputView> in;
        OK(video->CreateVideoProcessorInputView(src,catalog.Get(),&v,&in));
        D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC w{};
        w.ViewDimension=D3D11_VPOV_DIMENSION_TEXTURE2D;
        ComPtr<ID3D11VideoProcessorOutputView> out;
        OK(video->CreateVideoProcessorOutputView(converted.Get(),catalog.Get(),&w,&out));
        D3D11_VIDEO_PROCESSOR_COLOR_SPACE rgb{},yuv{};
        yuv.YCbCr_Matrix=hd;yuv.Nominal_Range=D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_16_235;
        rgb.Nominal_Range=D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_0_255;
        processing->VideoProcessorSetStreamColorSpace(processor.Get(),0,&rgb);
        processing->VideoProcessorSetOutputColorSpace(processor.Get(),&yuv);
        D3D11_VIDEO_PROCESSOR_STREAM stream{};stream.Enable=TRUE;stream.pInputSurface=in.Get();
        OK(processing->VideoProcessorBlt(processor.Get(),out.Get(),0,1,&stream));
        return converted.Get();
    }
    // Just one readback for the local Minecraft texture. The encoder reads the original GPU texture.
    bool read(ID3D11Texture2D* src,uint8_t* rgba,bool bgra){
        if(!staging)staging=make(bgra?DXGI_FORMAT_B8G8R8A8_UNORM:DXGI_FORMAT_R8G8B8A8_UNORM,0);
        context->CopyResource(staging.Get(),src);
        D3D11_MAPPED_SUBRESOURCE mapped{};OK(context->Map(staging.Get(),0,D3D11_MAP_READ,0,&mapped));
        bool same=true;
        const auto swap=_mm_setr_epi8(2,1,0,3,6,5,4,7,10,9,8,11,14,13,12,15);
        for(int y=0;y<H;y++){
            auto s=static_cast<uint8_t*>(mapped.pData)+y*mapped.RowPitch;
            auto p=rgba+y*W*4;
            if(!bgra){memcpy(p,s,W*4);continue;}
            for(int x=0;x<W*4;x+=16){
                auto v=_mm_shuffle_epi8(_mm_loadu_si128((const __m128i*)(s+x)),swap);
                auto dst=(__m128i*)(p+x);
                if(same&&_mm_movemask_epi8(_mm_cmpeq_epi8(v,_mm_loadu_si128(dst)))!=65535)same=false;
                _mm_storeu_si128(dst,v);
            }
        }
        context->Unmap(staging.Get(),0);
        return same;
    }
    ID3D11Texture2D* nv12(const uint8_t* rgba,ID3D11Texture2D* src,bool hd){
        if(!src){
            if(!input)input=make(DXGI_FORMAT_R8G8B8A8_UNORM,D3D11_BIND_RENDER_TARGET);
            context->UpdateSubresource(input.Get(),0,nullptr,rgba,W*4,Raw);
            src=input.Get();
        }
        return convert(src,0,hd);
    }
};
