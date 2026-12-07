package com.zhaomian.oslab;
import android.os.Bundle;
import com.zhaomian.oslab.IFaceInferenceCallback;
oneway interface IFaceInferenceService {
    void analyze(long requestId, in Bundle request, IFaceInferenceCallback callback);
    void ping(IFaceInferenceCallback callback);
    void terminateForDebug();
}
