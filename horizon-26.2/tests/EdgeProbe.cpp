// GPU regression for the NGX rotation fill at the display edges. Uses only synthetic textures.
#define wmain mfg_base_probe
#include "../mfg/native/bridge.cpp"
#undef wmain
#include <array>
#include <cmath>

static constexpr int W=1920,H=1080;
struct Probe {
    Link bridge;
    ComPtr<ID3D12Resource> input,output;
    ComPtr<ID3D12CommandAllocator> alloc;
    ComPtr<ID3D12GraphicsCommandList> list;
    UINT64 step=0;
    D3D12_PLACED_SUBRESOURCE_FOOTPRINT colour{},z{};
    UINT64 bytes=0,all=0;
    HANDLE event=CreateEventW(nullptr,FALSE,FALSE,nullptr);
    void setup() {
        bridge.create(0,W,H,W/2,H/2);
        auto dev=bridge.dev.Get();
        auto c=bridge.colour->GetDesc(),d=bridge.depth->GetDesc();
        dev->GetCopyableFootprints(&c,0,1,0,&colour,nullptr,nullptr,&bytes);
        dev->GetCopyableFootprints(&d,0,1,bytes,&z,nullptr,nullptr,&all);
        all+=bytes+512;
        auto create=[&](auto& b,D3D12_HEAP_TYPE type,D3D12_RESOURCE_STATES state){
            D3D12_HEAP_PROPERTIES heap{type};heap.CreationNodeMask=heap.VisibleNodeMask=1;
            D3D12_RESOURCE_DESC desc{};desc.Dimension=D3D12_RESOURCE_DIMENSION_BUFFER;
            desc.Width=all;desc.Height=desc.DepthOrArraySize=desc.MipLevels=desc.SampleDesc.Count=1;
            desc.Layout=D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
            ok(dev->CreateCommittedResource(&heap,D3D12_HEAP_FLAG_NONE,&desc,state,nullptr,IID_PPV_ARGS(&b)),"buffer");
        };
        create(input,D3D12_HEAP_TYPE_UPLOAD,D3D12_RESOURCE_STATE_GENERIC_READ);
        create(output,D3D12_HEAP_TYPE_READBACK,D3D12_RESOURCE_STATE_COPY_DEST);
        unsigned char* buf;
        ok(input->Map(0,nullptr,(void**)&buf),"upload");
        for(int y=0;y<H;y++)for(int x=0;x<W;x++){
            unsigned char* px=buf+colour.Offset+y*colour.Footprint.RowPitch+x*4;
            px[0]=x%192;px[1]=y%192;px[2]=((x/13+y/17)%2)?240:10;px[3]=255;
        }
        for(int y=0;y<H/2;y++)for(int x=0;x<W/2;x++){
            float v=0.005f;
            memcpy(buf+z.Offset+y*z.Footprint.RowPitch+4*x,&v,4);
        }
        input->Unmap(0,nullptr);
        ok(dev->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,IID_PPV_ARGS(&alloc)),"alloc");
        ok(dev->CreateCommandList(0,D3D12_COMMAND_LIST_TYPE_DIRECT,alloc.Get(),nullptr,IID_PPV_ARGS(&list)),"commands");
        ok(list->Close(),"close");
    }
    void copy(bool upload) {
        ok(alloc->Reset(),"reset allocator");ok(list->Reset(alloc.Get(),nullptr),"reset list");
        auto transfer=[&](ID3D12Resource* img,D3D12_PLACED_SUBRESOURCE_FOOTPRINT fp){
            D3D12_RESOURCE_BARRIER b{};b.Transition.pResource=img;
            b.Transition.StateBefore=D3D12_RESOURCE_STATE_COMMON;b.Transition.StateAfter=upload?D3D12_RESOURCE_STATE_COPY_DEST:D3D12_RESOURCE_STATE_COPY_SOURCE;
            list->ResourceBarrier(1,&b);
            D3D12_TEXTURE_COPY_LOCATION a{},c{};
            a.pResource=img;a.Type=D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
            c.pResource=upload?input.Get():output.Get();c.Type=D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;c.PlacedFootprint=fp;
            list->CopyTextureRegion(upload?&a:&c,0,0,0,upload?&c:&a,nullptr);
            std::swap(b.Transition.StateBefore,b.Transition.StateAfter);
            list->ResourceBarrier(1,&b);
        };
        transfer(bridge.colour.Get(),colour);if(upload)transfer(bridge.depth.Get(),z);
        ok(list->Close(),"close");
        ID3D12CommandList* cmds[]={list.Get()};bridge.queue->ExecuteCommandLists(1,cmds);
        ok(bridge.queue->Signal(bridge.fence.Get(),++step),"signal");
        ok(bridge.fence->SetEventOnCompletion(step,event),"event");
        if(WaitForSingleObject(event,8000)!=WAIT_OBJECT_0)throw std::runtime_error("timeout");
    }
    int check(float dx,float dy){
        float m[]={.8032643f,0,0,0, 0,1.4280255f,0,0, 0,0,2.4414658e-5f,-1, 0,0,.050001223f,0,
                   1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
        fw::runtime::Inputs in;float t[32];
        if(!camera(in,m,dx,dy,2)||!fw::math::MatrixBuffer(in.target_view.data(),in.target_proj.data(),in.drawn_view.data(),in.drawn_proj.data(),t))throw std::runtime_error("matrix");
        copy(true);
        if(!bridge.warp(m,dx,dy))throw std::runtime_error(bridge.host.why());
        copy(false);
        unsigned char* buf;ok(output->Map(0,nullptr,(void**)&buf),"readback");
        int outside=0,bad=0,local=0,badlocal=0,insideBad=0;
        for(int y=0;y<H;y++)for(int x=0;x<W;x++){
            float u=(x+.5f)*2/W-1,v=1-(y+.5f)*2/H;
            auto at=[&](int i){return u*t[i]+v*t[4+i]+.001f*t[8+i]+t[12+i];};
            float a=(.5f+.5f*at(0)/at(3))*W-.5f,b=(.5f-.5f*at(1)/at(3))*H-.5f;
            bool out=a<-.01f||a>W-1+.01f||b<-.01f||b>H-1+.01f;
            // Independently evaluate the smooth border map in pixel coordinates.
            auto bounded=[](int pos,float src,int extent){
                float shift=src-pos;
                float room=shift>0?extent-.5f-pos:pos+.5f;
                if(room<3.f*fabs(shift)) {
                    float t=room/(3.f*fabs(shift));
                    src=pos+shift*(2*t-t*t);
                }
                return std::clamp(src,0.f,float(extent-1));
            };
            a=bounded(x,a,W);b=bounded(y,b,H);
            auto px=buf+colour.Offset+y*colour.Footprint.RowPitch+x*4;
            auto blend=[](float v){int x=int(v);return x%192+(v-x)*((x+1)%192-x%192);};
            bool mismatch=fabs(px[0]-blend(a))>3||fabs(px[1]-blend(b))>3;
            if(out){
                outside++;bad+=mismatch;
                if(x>=W-192&&y<160){local++;badlocal+=mismatch;}
            }else if(mismatch&&a>2&&a<W-3&&b>2&&b<H-3)insideBad++;
        }
        printf("yaw=%+.3f pitch=%+.3f outer err=%d/%d top-right err=%d/%d interior err=%d\n",dx,dy,bad,outside,badlocal,local,insideBad);
        output->Unmap(0,nullptr);return bad;
    }
    ~Probe(){CloseHandle(event);}
};
int wmain(int argc,wchar_t**argv){
    if(argc!=2)return 2;
    dir=argv[1]; ini=dir/L"MFGAdaUnlock.ini";
    mfgModule=LoadLibraryExW((dir/L"renodx-mfgunlock.addon64").c_str(),nullptr,LOAD_LIBRARY_AS_DATAFILE|LOAD_LIBRARY_AS_IMAGE_RESOURCE);
    try {
        Probe p;p.setup();
        for(auto [dx,dy]:std::array<std::pair<float,float>,9>{{{0.f,0.f},{.13f,-.065f},{.8f,-.3f},{1.6f,-1.2f},{-1.6f,1.2f},{-1.6f,-1.2f},{1.6f,1.2f},{0.f,-1.f},{1.f,0.f}}})p.check(dx,dy);
        return 0;
    } catch (const std::exception& e){logWarp(e.what());return 3;}
}
