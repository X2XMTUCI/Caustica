// Included inside MFG's Host by build.py. Only the pre-HUD scene and NGX
// output are bound. A slot is reused only after Host has waited on its fence.
Microsoft::WRL::ComPtr<ID3D12DescriptorHeap> border_heap_;
Microsoft::WRL::ComPtr<ID3D12RootSignature> border_root_;
Microsoft::WRL::ComPtr<ID3D12PipelineState> border_pipeline_;
UINT border_stride_ = 0;
bool PrepareBorder() {
    if (border_pipeline_) return true;
    D3D12_DESCRIPTOR_RANGE ranges[] = {
        {D3D12_DESCRIPTOR_RANGE_TYPE_SRV,1,0,0,0},
        {D3D12_DESCRIPTOR_RANGE_TYPE_UAV,1,0,0,1}
    };
    D3D12_ROOT_PARAMETER params[2]{};
    params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
    params[0].Constants = {0,0,20};
    params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[1].DescriptorTable = {2,ranges};
    D3D12_STATIC_SAMPLER_DESC linear{};
    linear.Filter=D3D12_FILTER_MIN_MAG_MIP_LINEAR;
    linear.AddressU=linear.AddressV=linear.AddressW=D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    linear.MaxLOD=D3D12_FLOAT32_MAX;
    linear.ShaderVisibility=D3D12_SHADER_VISIBILITY_ALL;
    D3D12_ROOT_SIGNATURE_DESC desc{2,params,1,&linear,D3D12_ROOT_SIGNATURE_FLAG_NONE};
    Microsoft::WRL::ComPtr<ID3DBlob> blob,errors;
    D3D12_DESCRIPTOR_HEAP_DESC heap{D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV,2*kSlots,D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE,0};
    if (FAILED(D3D12SerializeRootSignature(&desc,D3D_ROOT_SIGNATURE_VERSION_1,&blob,&errors)) ||
        FAILED(device_->CreateRootSignature(0,blob->GetBufferPointer(),blob->GetBufferSize(),IID_PPV_ARGS(&border_root_))) ||
        FAILED(device_->CreateDescriptorHeap(&heap,IID_PPV_ARGS(&border_heap_)))) return false;
    border_stride_=device_->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
    D3D12_COMPUTE_PIPELINE_STATE_DESC pso{};
    pso.pRootSignature=border_root_.Get();
    pso.CS={kBorderBytecode,sizeof(kBorderBytecode)};
    if (FAILED(device_->CreateComputePipelineState(&pso,IID_PPV_ARGS(&border_pipeline_)))) return false;
    Log("MFG-VK bounded turn ready (precompiled, pre-UI).");
    return true;
}
void BoundTurn(ID3D12GraphicsCommandList* l, const Inputs& in, const float* matrix, uint32_t slot) {
    auto cpu=border_heap_->GetCPUDescriptorHandleForHeapStart();
    auto gpu=border_heap_->GetGPUDescriptorHandleForHeapStart();
    cpu.ptr+=SIZE_T(slot)*2*border_stride_;
    gpu.ptr+=UINT64(slot)*2*border_stride_;
    D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
    srv.ViewDimension=D3D12_SRV_DIMENSION_TEXTURE2D;
    srv.Shader4ComponentMapping=D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    srv.Texture2D.MipLevels=1;
    srv.Format=Typed(colour_->GetDesc().Format);
    device_->CreateShaderResourceView(colour_.Get(),&srv,cpu);
    cpu.ptr+=border_stride_;
    D3D12_UNORDERED_ACCESS_VIEW_DESC uav{};
    uav.ViewDimension=D3D12_UAV_DIMENSION_TEXTURE2D;
    uav.Format=Typed(output_->GetDesc().Format);
    device_->CreateUnorderedAccessView(output_.Get(),nullptr,&uav,cpu);
    D3D12_RESOURCE_BARRIER sync{};
    sync.Type=D3D12_RESOURCE_BARRIER_TYPE_UAV;
    sync.UAV.pResource=output_.Get();
    l->ResourceBarrier(1,&sync);
    ID3D12DescriptorHeap* heaps[]={border_heap_.Get()};
    l->SetDescriptorHeaps(1,heaps);
    l->SetComputeRootSignature(border_root_.Get());
    l->SetPipelineState(border_pipeline_.Get());
    struct { float m[16]; uint32_t w,h; float farZ; uint32_t flags; } pc{};
    static_assert(sizeof(pc)==80);
    std::memcpy(pc.m,matrix,64);
    pc.w=width_;pc.h=height_;pc.farZ=in.depth_inverted?0.001f:0.999f;pc.flags=in.debug?64u:0u;
    l->SetComputeRoot32BitConstants(0,20,&pc,0);
    l->SetComputeRootDescriptorTable(1,gpu);
    l->Dispatch((width_+7)/8,(height_+7)/8,1);
    l->ResourceBarrier(1,&sync);
}
