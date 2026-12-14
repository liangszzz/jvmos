@echo off
rem CPU build of llama.cpp b13043 with MSVC: only for its import libraries (llama.lib, ggml*.lib) to link v7shim.dll.
rem At run time v7shim.dll is used with the official b13043 CUDA DLLs (deps\bin-cuda), same tag and ABI.
call "C:\Program Files\Microsoft Visual Studio\18\Community\VC\Auxiliary\Build\vcvars64.bat" >nul
set PATH=C:\Program Files\Microsoft Visual Studio\18\Community\Common7\IDE\CommonExtensions\Microsoft\CMake\CMake\bin;C:\Program Files\Microsoft Visual Studio\18\Community\Common7\IDE\CommonExtensions\Microsoft\CMake\Ninja;%PATH%
set LL=D:\workspace\ryo-work\jvmos-v7\deps\llama.cpp
cmake -S %LL% -B %LL%\build-cpu -G Ninja -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON -DGGML_NATIVE=ON -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_SERVER=OFF -DLLAMA_BUILD_TOOLS=OFF -DLLAMA_CURL=OFF || exit /b 1
cmake --build %LL%\build-cpu -j 16 --target llama ggml ggml-base || exit /b 1
cd /d D:\workspace\ryo-work\jvmos-v7\native
cl /nologo /O2 /LD /I%LL%\include /I%LL%\ggml\include v7shim.c /Fe:v7shim.dll /link /LIBPATH:%LL%\build-cpu\src /LIBPATH:%LL%\build-cpu\ggml\src llama.lib ggml.lib ggml-base.lib || exit /b 1
copy /y v7shim.dll D:\workspace\ryo-work\jvmos-v7\deps\bin-cuda\ >nul
echo SHIM-OK
