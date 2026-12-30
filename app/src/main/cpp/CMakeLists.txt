cmake_minimum_required(VERSION 3.18.1)
project(fkd CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# مساعد تنفيذي (مو مكتبة). نسميه libfkd.so عشان Gradle يحطه ضمن ملفات native في الـ APK،
# والتطبيق ينسخه ويشغّله بصلاحية root أو shell.
add_executable(fkd_exe fkd.cpp)
set_target_properties(fkd_exe PROPERTIES OUTPUT_NAME "libfkd.so" PREFIX "" SUFFIX "")
target_compile_options(fkd_exe PRIVATE -O2 -fPIE)
target_link_options(fkd_exe PRIVATE -pie)
