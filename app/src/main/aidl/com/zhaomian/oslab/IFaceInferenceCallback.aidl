package com.zhaomian.oslab;
import android.os.Bundle;
oneway interface IFaceInferenceCallback {
    void onResult(long requestId, in Bundle result);
}
