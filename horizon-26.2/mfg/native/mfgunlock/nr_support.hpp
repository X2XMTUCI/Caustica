#include <windows.h>
#include <d3d12.h>
#pragma comment(lib, "d3d12.lib")  // D3D12GetDebugInterface (DRED, [Diagnostics] ForceDRED)
#include <dxgi1_4.h>
#include <d3dcompiler.h>
#include <softpub.h>
#include <wintrust.h>
#include <wrl/client.h>

#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <cwctype>
#include <filesystem>
#include <mutex>
#include <string>
#include <vector>


namespace mfgunlock::nr::internal {
inline bool SignedByNvidia(const std::wstring& path) {
  // Loaded on use: the add-on's imports stay KERNEL32, USER32 and VERSION (xemfg_addon_imports).
  const HMODULE wintrust = LoadLibraryExW(L"wintrust.dll", nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32);
  const HMODULE crypt32 = LoadLibraryExW(L"crypt32.dll", nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32);
  if (!wintrust || !crypt32) return false;
  const auto WinVerifyTrust =
      reinterpret_cast<LONG(WINAPI*)(HWND, GUID*, LPVOID)>(GetProcAddress(wintrust, "WinVerifyTrust"));
  const auto WTHelperProvDataFromStateData = reinterpret_cast<CRYPT_PROVIDER_DATA*(WINAPI*)(HANDLE)>(
      GetProcAddress(wintrust, "WTHelperProvDataFromStateData"));
  const auto WTHelperGetProvSignerFromChain = reinterpret_cast<CRYPT_PROVIDER_SGNR*(WINAPI*)(
      CRYPT_PROVIDER_DATA*, DWORD, BOOL, DWORD)>(GetProcAddress(wintrust, "WTHelperGetProvSignerFromChain"));
  const auto CertGetNameStringW = reinterpret_cast<DWORD(WINAPI*)(PCCERT_CONTEXT, DWORD, DWORD, void*, LPWSTR, DWORD)>(
      GetProcAddress(crypt32, "CertGetNameStringW"));
  if (!WinVerifyTrust || !WTHelperProvDataFromStateData || !WTHelperGetProvSignerFromChain || !CertGetNameStringW)
    return false;
  WINTRUST_FILE_INFO file{sizeof(file), path.c_str(), nullptr, nullptr};
  GUID action = WINTRUST_ACTION_GENERIC_VERIFY_V2;
  WINTRUST_DATA data{};
  data.cbStruct = sizeof(data);
  data.dwUIChoice = WTD_UI_NONE;
  data.fdwRevocationChecks = WTD_REVOKE_NONE;
  data.dwUnionChoice = WTD_CHOICE_FILE;
  data.pFile = &file;
  data.dwStateAction = WTD_STATEACTION_VERIFY;
  bool nvidia = false;
  if (WinVerifyTrust(static_cast<HWND>(INVALID_HANDLE_VALUE), &action, &data) == ERROR_SUCCESS)
    if (CRYPT_PROVIDER_DATA* provider = WTHelperProvDataFromStateData(data.hWVTStateData))
      if (CRYPT_PROVIDER_SGNR* signer = WTHelperGetProvSignerFromChain(provider, 0, FALSE, 0))
        if (signer->csCertChain > 0 && signer->pasCertChain[0].pCert) {
          wchar_t name[256]{};
          CertGetNameStringW(signer->pasCertChain[0].pCert, CERT_NAME_SIMPLE_DISPLAY_TYPE, 0, nullptr, name, 256);
          nvidia = std::wstring(name) == L"NVIDIA Corporation";
        }
  data.dwStateAction = WTD_STATEACTION_CLOSE;
  WinVerifyTrust(static_cast<HWND>(INVALID_HANDLE_VALUE), &action, &data);
  return nvidia;
}
struct Runtime {
  static std::string FileVersion(const std::wstring& path) {
    DWORD ignored = 0;
    const DWORD size = GetFileVersionInfoSizeW(path.c_str(), &ignored);
    if (size == 0) return {};
    std::vector<uint8_t> data(size);
    VS_FIXEDFILEINFO* info = nullptr;
    UINT bytes = 0;
    if (!GetFileVersionInfoW(path.c_str(), 0, size, data.data()) ||
        !VerQueryValueW(data.data(), L"\\", reinterpret_cast<void**>(&info), &bytes) || info == nullptr)
      return {};
    char text[64];
    std::snprintf(text, sizeof(text), "%u.%u.%u.%u", HIWORD(info->dwFileVersionMS), LOWORD(info->dwFileVersionMS),
                  HIWORD(info->dwFileVersionLS), LOWORD(info->dwFileVersionLS));
    return text;
  }
  static std::wstring ExtractShim() {
    HMODULE self = mfgModule;
    HRSRC info = FindResourceW(self, L"MFGUNLOCK_NR_SHIM", MAKEINTRESOURCEW(10));
    HGLOBAL data = info ? LoadResource(self, info) : nullptr;
    const auto* bytes = data ? static_cast<const uint8_t*>(LockResource(data)) : nullptr;
    const DWORD size = info ? SizeofResource(self, info) : 0;
    if (!bytes || !size) return {};
    uint64_t hash = 1469598103934665603ull;
    for (DWORD i = 0; i < size; ++i) hash = (hash ^ bytes[i]) * 1099511628211ull;
    wchar_t base[MAX_PATH]{};
    if (!GetEnvironmentVariableW(L"LOCALAPPDATA", base, MAX_PATH)) GetTempPathW(MAX_PATH, base);
    wchar_t leaf[64];
    std::swprintf(leaf, 64, L"%lu-%016llx", static_cast<unsigned long>(size), static_cast<unsigned long long>(hash));
    const std::filesystem::path dir = std::filesystem::path(base) / L"MFGUnlock" / L"DLSS5" / leaf;
    const std::filesystem::path file = dir / L"mfgunlock_nvngx.dll";
    std::error_code error;
    if (std::filesystem::exists(file, error) && std::filesystem::file_size(file, error) == size) {
      std::ifstream src(file,std::ios::binary); std::vector<uint8_t> disk(size);
      if(src.read(reinterpret_cast<char*>(disk.data()),size) && std::memcmp(disk.data(),bytes,size)==0) return file.wstring();
      return {};
    }
    std::filesystem::create_directories(dir, error);
    const std::filesystem::path temp = dir / (std::wstring(L"mfgunlock_nvngx.dll.") + std::to_wstring(GetCurrentProcessId()));
    HANDLE h = CreateFileW(temp.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (h == INVALID_HANDLE_VALUE) return {};
    DWORD written = 0;
    const BOOL ok = WriteFile(h, bytes, size, &written, nullptr) && written == size;
    CloseHandle(h);
    if (!ok || !MoveFileExW(temp.c_str(), file.c_str(), MOVEFILE_REPLACE_EXISTING)) {
      DeleteFileW(temp.c_str());
      if (!std::filesystem::exists(file, error)) return {};
    }
    char t[MAX_PATH + 64];
    std::snprintf(t, sizeof(t), "the shim was written from the add-on to %ls", file.c_str());
    logWarp(t);
    return file.wstring();
  }
};
}
