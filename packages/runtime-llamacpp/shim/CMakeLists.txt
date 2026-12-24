cmake_minimum_required(VERSION 3.16)
project(nova_chat LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(NOT DEFINED LLAMA_CPP_DIR)
    message(FATAL_ERROR "LLAMA_CPP_DIR must be set to the llama.cpp checkout directory")
endif()

add_subdirectory("${LLAMA_CPP_DIR}" llama.cpp)

add_library(nova_chat STATIC nova_chat.cpp)
target_include_directories(nova_chat PUBLIC "${CMAKE_CURRENT_SOURCE_DIR}" "${LLAMA_CPP_DIR}/tools/mtmd")
target_link_libraries(nova_chat PUBLIC mtmd llama-common llama)

install(TARGETS nova_chat ARCHIVE DESTINATION lib)
