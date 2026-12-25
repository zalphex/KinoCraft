#pragma once
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Graphics.Capture.h>
#include <winrt/Windows.Graphics.DirectX.Direct3D11.h>
#include <windows.graphics.capture.interop.h>
#include <windows.graphics.directx.direct3d11.interop.h>
#include <windows.graphics.directx.direct3d11.h>

namespace gc=winrt::Windows::Graphics::Capture;
namespace dx=winrt::Windows::Graphics::DirectX;

// Only the HWND announced by our own KinoHost child. Cannot select the desktop,
// follow the foreground window, or capture a different app after HWND recycling.
struct WindowFeed {
    gc::Direct3D11CaptureFramePool pool{nullptr};
    gc::GraphicsCaptureSession session{nullptr};
    gc::GraphicsCaptureItem item{nullptr};
    dx::Direct3D11::IDirect3DDevice direct{nullptr};
    std::shared_ptr<void> arrival{CreateEventW(nullptr,FALSE,FALSE,nullptr),CloseHandle};
    HWND hwnd;
    DWORD pid;
    ComPtr<ID3D11Texture2D> current;
    ComPtr<ID3D11DeviceContext> context;
    bool valid()const{
        DWORD owner=0;
        return pid!=0&&GetWindowThreadProcessId(hwnd,&owner)&&owner==pid&&GetAncestor(hwnd,GA_ROOT)==hwnd;
    }
    WindowFeed(HWND h,DWORD owner,ID3D11Device* device):hwnd(h),pid(owner){
        if(!valid()||!gc::GraphicsCaptureSession::IsSupported())throw E_FAIL;
        auto create=winrt::get_activation_factory<gc::GraphicsCaptureItem,IGraphicsCaptureItemInterop>();
        OK(create->CreateForWindow(hwnd,winrt::guid_of<gc::GraphicsCaptureItem>(),winrt::put_abi(item)));
        auto size=item.Size();
        if(!valid()||size.Width!=W||size.Height!=H)throw E_INVALIDARG;
        ComPtr<IDXGIDevice> source;
        OK(device->QueryInterface(IID_PPV_ARGS(&source)));
        winrt::com_ptr<IInspectable> wrapped;
        OK(CreateDirect3D11DeviceFromDXGIDevice(source.Get(),wrapped.put()));
        direct=wrapped.as<dx::Direct3D11::IDirect3DDevice>();
        pool=gc::Direct3D11CaptureFramePool::CreateFreeThreaded(direct,dx::DirectXPixelFormat::B8G8R8A8UIntNormalized,3,size);
        if(!arrival)throw E_FAIL;
        pool.FrameArrived([event=arrival](auto const&,auto const&){SetEvent(event.get());});
        session=pool.CreateCaptureSession(item);
        if(auto v=session.try_as<gc::IGraphicsCaptureSession2>())v.IsCursorCaptureEnabled(false);
        device->GetImmediateContext(&context);
        D3D11_TEXTURE2D_DESC desc{};
        desc.Width=W;desc.Height=H;desc.MipLevels=desc.ArraySize=desc.SampleDesc.Count=1;
        desc.Format=DXGI_FORMAT_B8G8R8A8_UNORM;desc.BindFlags=D3D11_BIND_SHADER_RESOURCE|D3D11_BIND_RENDER_TARGET;
        OK(device->CreateTexture2D(&desc,nullptr,&current));
        // Do not quantize to the default compositor capture interval. The Java
        // producer schedules the output at 60 Hz. Old Windows builds keep their default.
        try{
            if(auto fast=session.try_as<gc::IGraphicsCaptureSession5>())
                fast.MinUpdateInterval(winrt::Windows::Foundation::TimeSpan{0});
        }catch(winrt::hresult_error const&){}
        session.StartCapture();
    }
    bool next(bool latest){
        if(!valid())throw E_ABORT;
        auto frame=pool.TryGetNextFrame();
        if(!frame){
            if(WaitForSingleObject(arrival.get(),45)!=WAIT_OBJECT_0)return false;
            frame=pool.TryGetNextFrame();
            if(!frame)return false;
        }
        // Preserve a second frame when two refreshes arrive together. During slow preview
        // or a large stall, drain old frames rather than rendering a backlog.
        if(latest||frame.SystemRelativeTime().count()+1000000<
                      int64_t(GetTickCount64())*10000){
            while(auto newer=pool.TryGetNextFrame())frame=std::move(newer);
        }
        if(frame.ContentSize().Width!=W||frame.ContentSize().Height!=H)throw E_INVALIDARG;
        auto surface=frame.Surface().as<Windows::Graphics::DirectX::Direct3D11::IDirect3DDxgiInterfaceAccess>();
        ComPtr<ID3D11Texture2D> tex;
        OK(surface->GetInterface(IID_PPV_ARGS(&tex)));
        D3D11_TEXTURE2D_DESC d{};tex->GetDesc(&d);
        if(d.Width!=W||d.Height!=H||d.Format!=DXGI_FORMAT_B8G8R8A8_UNORM)throw E_INVALIDARG;
        context->CopyResource(current.Get(),tex.Get());
        return true;
    }
    ~WindowFeed(){
        try{if(session)session.Close();if(pool)pool.Close();}catch(...){}
    }
};
