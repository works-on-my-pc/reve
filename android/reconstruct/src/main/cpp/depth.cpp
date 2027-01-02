#include <jni.h>
#include <array>
#include <cmath>
#include <vector>

using Point = std::array<float,3>;

// Reject uncertain samples and discontinuities before triangulating. ARCore
// optical depth is measured along -Z. Never bridge missing pixels as floor.
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_revellc_reconstruct_SpatialCamera_mesh(JNIEnv *env, jobject,
    jobject depth, jobject confidence, jint w, jint h, jint row, jint pixel,
    jint cr, jint cp, jfloatArray calibration, jfloatArray pose) {
    auto d = static_cast<unsigned char*>(env->GetDirectBufferAddress(depth));
    auto c = static_cast<unsigned char*>(env->GetDirectBufferAddress(confidence));
    if (!d || !c || w<2 || h<2 || w>4096 || h>4096 || pixel<2 || cp<1 ||
        row<1 || cr<1 || (h-1LL)*row+(w-1LL)*pixel+2>env->GetDirectBufferCapacity(depth) ||
        (h-1LL)*cr+(w-1LL)*cp+1>env->GetDirectBufferCapacity(confidence) ||
        env->GetArrayLength(calibration)!=4 || env->GetArrayLength(pose)!=16)
        return env->NewFloatArray(0);
    float k[4],m[16];
    env->GetFloatArrayRegion(calibration,0,4,k);
    env->GetFloatArrayRegion(pose,0,16,m);
    if(k[0]<=0 || k[1]<=0) return env->NewFloatArray(0);
    auto point=[&](int x,int y,Point& p){
        auto z0=d+y*row+x*pixel;
        float z=(z0[0]+256*z0[1])*0.001f;
        if(c[y*cr+x*cp]<128 || z<0.2f || z>6.f) return false;
        float u=(x-k[2])*z/k[0],v=(k[3]-y)*z/k[1];
        for(int i=0;i<3;++i)p[i]=m[12+i]+u*m[i]+v*m[i+4]-z*m[i+8];
        return true;
    };
    std::vector<float> triangles;
    auto add=[&](const Point& a,const Point& b,const Point& c){
        for(int i=0;i<3;++i)
            if(std::abs(a[i]-b[i])>.20f || std::abs(b[i]-c[i])>.20f || std::abs(c[i]-a[i])>.20f)return;
        for(auto p:{a,b,c})triangles.insert(triangles.end(),p.begin(),p.end());
    };
    int step=std::max(1,w/96);
    for(int y=0;y+step<h;y+=step)for(int x=0;x+step<w;x+=step){
        Point a,b,c0,e;
        if(!point(x,y,a)||!point(x+step,y+step,c0))continue;
        if(point(x+step,y,b))add(a,c0,b);
        if(point(x,y+step,e))add(a,e,c0);
    }
    auto result=env->NewFloatArray(triangles.size());
    if(!triangles.empty())env->SetFloatArrayRegion(result,0,triangles.size(),triangles.data());
    return result;
}
