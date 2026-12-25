#include <windows.h>
#include <d3dcompiler.h>
#include <wrl/client.h>
#include <cstdio>
int wmain(int argc, wchar_t** argv) {
    if(argc != 2) return 1;
    Microsoft::WRL::ComPtr<ID3DBlob> code,errors;
    HRESULT hr=D3DCompileFromFile(argv[1],nullptr,D3D_COMPILE_STANDARD_FILE_INCLUDE,
        "main","cs_5_0",D3DCOMPILE_OPTIMIZATION_LEVEL3,0,&code,&errors);
    if(errors) fwrite(errors->GetBufferPointer(),1,errors->GetBufferSize(),stderr);
    if(FAILED(hr)) return 1;
    FILE* f=nullptr;
    if(fopen_s(&f,"border_bytecode.hpp","wb")!=0)return 2;
    fprintf(f,"static constexpr unsigned char kBorderBytecode[] = {\n");
    auto data=static_cast<const unsigned char*>(code->GetBufferPointer());
    for(size_t i=0;i<code->GetBufferSize();i++)fprintf(f,"0x%02x,%s",data[i],i%16==15?"\n":"");
    fprintf(f,"\n};\n");
    return fclose(f)!=0;
}
