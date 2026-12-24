cmake_minimum_required(VERSION 3.22.1)
project("geocommand")

add_library(geocommand SHARED native-lib.cpp)

find_library(log-lib log)
target_link_libraries(geocommand ${log-lib} -fopenmp)
