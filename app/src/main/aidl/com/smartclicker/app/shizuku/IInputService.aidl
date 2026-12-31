package com.smartclicker.app.shizuku;

interface IInputService {
    String describe() = 1;
    ParcelFileDescriptor open(String path) = 2;
    int eventSize() = 3;
    void destroy() = 16777114;
}
