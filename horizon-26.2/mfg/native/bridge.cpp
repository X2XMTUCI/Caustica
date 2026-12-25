// Caustica Vulkan <-> MFG Unlock Frame Warp. Only cross-API resources and mouse delivery are new.
// The NGX host, camera math, parameters, and signature check come from MFG Unlock 1.13.0 (MIT).
#include <windows.h>
#include <jni.h>
#include <cstdio>
#include <memory>
#include <algorithm>
#include <stdexcept>
#include <dxgi1_6.h>
static HMODULE mfgModule;
static void logWarp(const char* msg) { fprintf(stderr,"[MFG-VK] %s\n",msg); fflush(stderr); }
#include "mfg_runtime.hpp"
using Microsoft::WRL::ComPtr;
namespace fw=mfgunlock::framewarp;
namespace fs=std::filesystem;
static void ok(HRESULT hr,const char* s) {
    if (FAILED(hr)) { fprintf(stderr,"[MFG-VK] %s: 0x%08lx\n",s,hr); throw std::runtime_error(s); }
}
static fs::path ini,dir;
static int setting(const wchar_t* name,int fallback) {
    return GetPrivateProfileIntW(L"FrameWarp",name,fallback,ini.c_str());
}
static bool camera(fw::runtime::Inputs& in,float *matrices,double dx,double dy,int maxDegrees) {
        namespace m=fw::math;
        float* v=matrices+16;
        m::Axes a{{v[0],v[4],v[8]},{v[1],v[5],v[9]},{-v[2],-v[6],-v[10]}};
        if(!m::Sound(a)||!std::isfinite(dx+dy)) return false;
        std::copy(matrices,matrices+16,in.drawn_proj.begin());
        in.target_proj=in.drawn_proj;
        double scale=m::kPi/180.0*std::min(1.0,maxDegrees/std::max(0.001,std::hypot(dx,dy)));
        auto target=m::Turned(a,{0,1,0},-dx*scale,-dy*scale);
        in.drawn_view=m::WorldToView(a,-1);in.target_view=m::WorldToView(target,-1);
        return true;
}
static int turnLimit=2;
struct Link {
    ComPtr<ID3D12Device> dev;
    ComPtr<ID3D12CommandQueue> queue;
    ComPtr<ID3D12Resource> colour, depth;
    ComPtr<ID3D12Fence> fence;
    HANDLE handles[3]{};
    fw::runtime::Host host;
    int dw=0, dh=0;
    bool debug=false;
    int grow=2, nearCm=75, maxDegrees=3;
    ~Link() {
        if (queue) host.Shutdown(queue.Get());
        for (auto h:handles) if(h) CloseHandle(h);
    }
    void configure() {
        debug=setting(L"Debug",0)!=0;
        nearCm=std::clamp(setting(L"HoldNearCm",0),0,300);
        grow=std::clamp(setting(L"HoldGrowPx",2),0,8);
        maxDegrees=std::clamp(setting(L"MaxDegrees",2),1,30);
    }
    void texture(ComPtr<ID3D12Resource>& dst,int w,int h,DXGI_FORMAT format,HANDLE* handle) {
        D3D12_HEAP_PROPERTIES heap{D3D12_HEAP_TYPE_DEFAULT};heap.CreationNodeMask=heap.VisibleNodeMask=1;
        D3D12_RESOURCE_DESC d{};
        d.Dimension=D3D12_RESOURCE_DIMENSION_TEXTURE2D; d.Width=w; d.Height=h;
        d.DepthOrArraySize=d.MipLevels=d.SampleDesc.Count=1;d.Format=format;
        ok(dev->CreateCommittedResource(&heap,D3D12_HEAP_FLAG_SHARED,&d,D3D12_RESOURCE_STATE_COMMON,nullptr,IID_PPV_ARGS(&dst)),"create shared texture");
        ok(dev->CreateSharedHandle(dst.Get(),nullptr,GENERIC_ALL,nullptr,handle),"share texture");
    }
    void create(int64_t luid,int w,int h,int rw,int rh) {
        wchar_t path[2048]{};
        if(!mfgModule) throw std::runtime_error("MFG Unlock is not active in ReShade");
        GetPrivateProfileStringW(L"FrameWarp",L"RuntimePath",L"",path,2048,ini.c_str());
        std::wstring configured(path);
        if (configured.empty()) configured=(dir/L"FrameWarp"/L"nvngx_latewarp.dll").wstring();
        host.Locate(dir,configured);
        if(!host.located()) throw std::runtime_error("MFG could not locate a signed Frame Warp runtime and its companion");
        ComPtr<IDXGIFactory4> factory; ok(CreateDXGIFactory1(IID_PPV_ARGS(&factory)),"factory");
        ComPtr<IDXGIAdapter1> adapter;
        if(luid) {
            LUID id; memcpy(&id,&luid,sizeof id);
            ok(factory->EnumAdapterByLuid(id,IID_PPV_ARGS(&adapter)),"match Vulkan GPU");
        }
#ifdef PROBE
        else for (UINT i=0;;i++) {
            ok(factory->EnumAdapters1(i,&adapter),"enumerate");
            DXGI_ADAPTER_DESC1 d; adapter->GetDesc1(&d);
            if(d.VendorId==0x10de) break;
            adapter.Reset();
        }
#endif
        DXGI_ADAPTER_DESC1 d{}; if(!adapter||FAILED(adapter->GetDesc1(&d))||d.VendorId!=0x10de)throw std::runtime_error("not an NVIDIA adapter");
        ok(D3D12CreateDevice(adapter.Get(),D3D_FEATURE_LEVEL_12_0,IID_PPV_ARGS(&dev)),"D3D12 device");
        D3D12_COMMAND_QUEUE_DESC qd{};qd.Type=D3D12_COMMAND_LIST_TYPE_DIRECT;
        ok(dev->CreateCommandQueue(&qd,IID_PPV_ARGS(&queue)),"direct queue");
        texture(colour,w,h,DXGI_FORMAT_R8G8B8A8_UNORM,&handles[0]);
        texture(depth,rw,rh,DXGI_FORMAT_R32_FLOAT,&handles[1]);
        dw=rw; dh=rh;
        ok(dev->CreateFence(0,D3D12_FENCE_FLAG_SHARED,IID_PPV_ARGS(&fence)),"timeline");
        ok(dev->CreateSharedHandle(fence.Get(),nullptr,GENERIC_ALL,nullptr,&handles[2]),"share timeline");
        configure();
        fprintf(stderr,"[MFG-VK] Matched %ls. Scene %dx%d, depth %dx%d\n",d.Description,w,h,rw,rh);
    }
    bool warp(float* matrices,double dx,double dy){
        fw::runtime::Inputs in;
        in.depth_inverted=true;
        in.depth_w=dw;in.depth_h=dh;
        in.depth=depth.Get();in.backbuffer=colour.Get();
        in.debug=debug; in.hold_near_m=nearCm*0.01f;in.hold_grow_px=grow;
        if(!camera(in,matrices,dx,dy,maxDegrees)) return false;
        return host.Warp(queue.Get(),in);
    }
};
static std::unique_ptr<Link> linkVK;
#ifdef PROBE
int wmain(int argc,wchar_t**argv){
    if(argc!=2)return 2;
    dir=argv[1]; ini=dir/L"MFGAdaUnlock.ini";
    mfgModule=LoadLibraryExW((dir/L"renodx-mfgunlock.addon64").c_str(),nullptr,LOAD_LIBRARY_AS_DATAFILE|LOAD_LIBRARY_AS_IMAGE_RESOURCE);
    try {
        Link bridge;
        bridge.create(0,1280,720,640,360);
        float m[]={0.9f,0,0,0, 0,1.6f,0,0, 0,0,0,-1, 0,0,0.05f,0,
                   1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
        bool valid=bridge.warp(m,1,0);
        if(!valid) {logWarp(bridge.host.why().c_str());return 1;}
        logWarp("D3D12 host test submitted"); return 0;
    } catch (const std::exception& e){logWarp(e.what());return 3;}
}
#else
#define JNI_FN(name) JNICALL Java_sungu_mfg_Warp_##name
extern "C" JNIEXPORT jint JNI_FN(config)(JNIEnv*,jclass) {
    try {
        HMODULE addon=GetModuleHandleW(L"renodx-mfgunlock.addon64");
        if(!addon||GetModuleHandleW(L"FrameWarp.addon64"))return -1;
        if(!mfgModule){
            wchar_t name[2048]{};
            if(!GetModuleFileNameW(addon,name,2048))return -1;
            mfgModule=addon;
            dir=fs::path(name).parent_path();ini=dir/L"MFGAdaUnlock.ini";
            logWarp("Vulkan adapter connected to ReShade / MFG Unlock");
        }
        if(linkVK)linkVK->configure();
        turnLimit=std::clamp(setting(L"MaxDegrees",2),1,30);
        wchar_t mode[64]{};
        GetPrivateProfileStringW(L"FrameWarp",L"VulkanBackend",L"Fast",mode,64,ini.c_str());
        int ms=setting(L"Enabled",0)? std::clamp(setting(L"MaxLeadMs",20),0,200):0;
        return ms>0 ? (ms | (_wcsicmp(mode,L"NGX")==0 ? 256:0)) : 0;
    } catch(...) {return -1;}
}
extern "C" JNIEXPORT jboolean JNI_FN(turn)(JNIEnv* env,jclass,jfloatArray data,jdouble yaw,jdouble pitch,jfloatArray transforms) {
    if(env->GetArrayLength(data)!=32)return false;
    float m[32],out[32];env->GetFloatArrayRegion(data,0,32,m);
    fw::runtime::Inputs in;
    if(!camera(in,m,yaw,pitch,turnLimit))return false;
    if(!fw::math::MatrixBuffer(in.target_view.data(),in.target_proj.data(),in.drawn_view.data(),in.drawn_proj.data(),out))return false;
    float push[]={out[0],out[4],out[8],out[12],out[1],out[5],out[9],out[13],out[3],out[7],out[11],out[15]};
    env->SetFloatArrayRegion(data,0,12,push);
    if(transforms && env->GetArrayLength(transforms)==32)env->SetFloatArrayRegion(transforms,0,32,out);
    return true;
}
extern "C" JNIEXPORT jboolean JNI_FN(dispatch)(JNIEnv*,jclass,jlong window){
    HWND w=(HWND)(intptr_t)window;
    if(!w||GetForegroundWindow()!=w||GetWindowThreadProcessId(w,nullptr)!=GetCurrentThreadId())return false;
    // Deliver pending motion to Minecraft's own GLFW window once, normally. Never register another
    // raw input device, capture from other windows, synthesize clicks or replace a game callback.
    MSG msg;
    for(int i=0;i<128 && PeekMessageW(&msg,w,WM_INPUT,WM_INPUT,PM_REMOVE);i++) {
        if(msg.message==WM_QUIT){PostQuitMessage((int)msg.wParam);return false;}
        DispatchMessageW(&msg);
    }
    return GetForegroundWindow()==w;
}
extern "C" JNIEXPORT jlongArray JNI_FN(open)(JNIEnv* env,jclass,jlong luid,jint w,jint h,jint rw,jint rh){
    try {
        if(linkVK||!luid)return nullptr;
        auto link=std::make_unique<Link>();
        link->create(luid,w,h,rw,rh);
        jlongArray a=env->NewLongArray(3);if(!a)return nullptr;
        jlong p[]={jlong(link->handles[0]),jlong(link->handles[1]),jlong(link->handles[2])};
        env->SetLongArrayRegion(a,0,3,p);
        linkVK=std::move(link);
        return a;
    }catch(const std::exception& e){logWarp(e.what());return nullptr;}
}
extern "C" JNIEXPORT jint JNI_FN(evaluate)(JNIEnv* env,jclass,jlong ready,jfloatArray data,jdouble yaw,jdouble pitch){
    Link* link=linkVK.get();
    if(!link||env->GetArrayLength(data)!=32)return -2;
    float m[32];env->GetFloatArrayRegion(data,0,32,m);
    if(FAILED(link->queue->Wait(link->fence.Get(),ready)))return -2;
    bool moved=false;
    try{moved=link->warp(m,yaw,pitch);}
    catch(...){logWarp("Error submitting warp");}
    if(FAILED(link->queue->Signal(link->fence.Get(),ready+1)))return -2;
    if(moved)return 1;
    if(link->host.state()!=fw::runtime::State::kReady) return -1;
    return 0;
}
extern "C" JNIEXPORT void JNI_FN(close)(JNIEnv*,jclass){
    if(linkVK) {
        char txt[160];
        snprintf(txt,sizeof txt,"MFG Host finished, warps=%llu",linkVK->host.warps());logWarp(txt);
        linkVK.reset();
    }
}
#endif
