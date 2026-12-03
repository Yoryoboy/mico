# Mico's noise suppressor: RNNoise (rnnoise/, see its README.md) behind a small JNI layer.
cmake_minimum_required(VERSION 3.22.1)
project(mico_rnnoise C)

set(RNNOISE ${CMAKE_CURRENT_SOURCE_DIR}/rnnoise)

add_library(mico_rnnoise SHARED
    mico_rnnoise_jni.c
    mico_denoise.c
    ${RNNOISE}/src/denoise.c
    ${RNNOISE}/src/rnn.c
    ${RNNOISE}/src/pitch.c
    ${RNNOISE}/src/kiss_fft.c
    ${RNNOISE}/src/celt_lpc.c
    ${RNNOISE}/src/nnet.c
    ${RNNOISE}/src/nnet_default.c
    ${RNNOISE}/src/parse_lpcnet_weights.c
    ${RNNOISE}/src/rnnoise_tables.c
    # The "little" v0.2 model (same layout as rnnoise_data.h, sparser GRUs).
    ${RNNOISE}/src/rnnoise_data_little.c
)

target_include_directories(mico_rnnoise PRIVATE ${CMAKE_CURRENT_SOURCE_DIR} ${RNNOISE}/include ${RNNOISE}/src)
# DISABLE_DEBUG_FLOAT drops the float copies of the int8 weights (only used for debugging).
target_compile_definitions(mico_rnnoise PRIVATE DISABLE_DEBUG_FLOAT)
# Release optimizations even in debug builds: the denoiser runs on every 10 ms chunk.
target_compile_options(mico_rnnoise PRIVATE
    -O2 -fvisibility=hidden -ffunction-sections -fdata-sections -Wno-unused-function)
target_link_options(mico_rnnoise PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
target_link_libraries(mico_rnnoise PRIVATE m)
