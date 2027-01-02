cmake_minimum_required(VERSION 3.22.1)
project(reconstruct)
add_library(reconstruct SHARED depth.cpp)
target_compile_features(reconstruct PRIVATE cxx_std_17)
