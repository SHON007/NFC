cmake_minimum_required(VERSION 3.22.1)
project("nfcnative")

add_library(
    nfcnative
    SHARED
    nfc_parser.cpp
)

find_library(
    log-lib
    log
)

target_link_libraries(
    nfcnative
    ${log-lib}
)
