cmake_minimum_required(VERSION 3.22.1)
project(roomsense_oboe LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(oboe REQUIRED CONFIG)

add_library(roomsense_oboe SHARED
    oboe_sonar_engine.cpp
)

target_link_libraries(roomsense_oboe
    PRIVATE
    oboe::oboe
    log
)
