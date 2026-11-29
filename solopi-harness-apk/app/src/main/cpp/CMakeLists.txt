cmake_minimum_required(VERSION 3.22.1)

project(solopi_runtime_helpers C)

add_executable(solopi_apt_method_launcher apt_method_launcher.c)

# Android packages native outputs by filename. Keep the .so suffix so AGP places
# this PIE executable in the APK native directory, where Android 16 permits exec.
set_target_properties(
    solopi_apt_method_launcher
    PROPERTIES
    OUTPUT_NAME "libsolopi_apt_method_launcher.so"
    SUFFIX ""
)

target_compile_options(
    solopi_apt_method_launcher
    PRIVATE
    -O2
    -fPIE
    -Wall
    -Wextra
    -Werror
)

target_link_options(
    solopi_apt_method_launcher
    PRIVATE
    -pie
    -Wl,-z,relro,-z,now
)
