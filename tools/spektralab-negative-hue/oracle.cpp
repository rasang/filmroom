// SPDX-License-Identifier: GPL-3.0-or-later
// Reuse the pinned SpektraLab C++ oracle without copying/modifying its arithmetic.
#define main upstream_negative_hue_test_main
#include "gpu_vulkan_negative_hue.cpp"
#undef main
#include <fstream>
#include <iomanip>
#include <iostream>
#include <stdexcept>

static Tables read_measured(const char* path) {
    Tables t;
    std::ifstream f(path,std::ios::binary);
    t.layers.resize(N*3*2); t.map.resize(S*S*2); t.gamut.resize(NH*NL);
    auto read=[&](auto& a){ f.read(reinterpret_cast<char*>(a.data()),a.size()*4); };
    read(t.p); read(t.layers); read(t.map); read(t.gamut);
    f.ignore(24); // the extractor appends 3 f64 gamma references; shader does not read them
    if (!f || f.peek()!=EOF) throw std::runtime_error("malformed pinned tables");
    return t;
}

static void write_fixture(Gpu* gpu,const char* file,const Tables& t,unsigned n,unsigned seed,bool hold_exposure=false) {
    std::mt19937 rng(seed);
    std::uniform_real_distribution<double> d(0.0,3.2), x(0.0,0.95);
    std::vector<float> neg(n*3), opt(n*3), gpu_out;
    for(unsigned i=0;i<n;++i) {
        double base=x(rng);
        for(unsigned c=0;c<3;++c) {
            neg[3*i+c]=float(i%7==0?1.2:d(rng));
            opt[3*i+c]=float(i%7==1?base:i%7==2?1e-12:x(rng));
        }
        if(i%7==3){opt[3*i]=0.9f;opt[3*i+1]=opt[3*i+2]=0.05f;}
        if(i%7==4)for(unsigned c=0;c<3;++c)neg[3*i+c]=-5.f;
    }
    // Guarantee f32 bit-pattern preservation for zero/sign in an optical bypass.
    opt[6]=-0.0f; opt[7]=0.0f; opt[8]=-0.0f;
    std::string error;
    auto up=[&](const auto& v){return gpu->upload(v.data(),v.size()*sizeof(float),error);};
    auto a=up(neg),b=up(opt),c=up(t.layers),d0=up(t.p),e=up(t.gamut),f=up(t.map);
    auto g=gpu->alloc(n*3*sizeof(float),error);
    unsigned meta[5]={n,N,NH,NL,S};
    if(!a||!b||!c||!d0||!e||!f||!g ||
       !gpu->dispatch("spk_negative_hue",{Arg::buf(a),Arg::buf(b),Arg::buf(c),Arg::buf(d0),Arg::buf(e),Arg::buf(f),Arg::inline_bytes(meta,5),Arg::buf(g)},n,error) ||
       !gpu->flush(error)||!read_test_buffer(gpu,g,gpu_out,error)) throw std::runtime_error(error);
    // Text fixture preserves double scalar output and float Vulkan output as distinct oracles.
    std::ofstream o(file); o << std::setprecision(17);
    auto write=[&](const auto& v){for(auto a0:v)o<<a0<<' ';};
    write(t.p);write(t.layers);write(t.gamut);write(t.map);o<<'\n';
    size_t copies=0, above_nominal=0; double max_error=0.;
    for (unsigned i=0;i<n;++i) {
        V3 dn={neg[3*i],neg[3*i+1],neg[3*i+2]}, dx={opt[3*i],opt[3*i+1],opt[3*i+2]};
        bool copied=false;
        V3 out=reference(t,i,dn,dx,copied);
        o<<i<<' '<<copied<<' ';write(dn);write(dx);write(out);
        write(std::array<float,3>{gpu_out[3*i],gpu_out[3*i+1],gpu_out[3*i+2]});o<<'\n';
        copies+=copied;
        for(unsigned j=0;j<3;++j) {
            double gpuval=gpu_out[3*i+j], err=std::abs(gpuval-out[j])/std::max(1.,std::abs(out[j]));
            max_error=std::max(max_error,err);
            above_nominal+=err>2e-5;
            if((copied && (gpuval!=dx[j] || std::signbit(gpuval)!=std::signbit(dx[j]))) ||
               !std::isfinite(gpuval) || err>1e-4)
                throw std::runtime_error("upstream scalar/Vulkan mismatch at "+std::to_string(i));
        }
    }
    if (!o || (hold_exposure ? copies!=n : copies==n||copies==0))throw std::runtime_error("fixture coverage failed");
    std::cout << file << ": " << n << ", bypass " << copies << ", upstream max f32 relative " << max_error << ", >2e-5 channels " << above_nominal << '\n';
}

int main(int argc,char** argv) {
    if(argc!=4){std::cerr<<"usage: oracle <Vulkan resources> <Portra 400NC tables> <Eterna 250D tables>\n";return 2;}
    try {
        std::string err;
        std::unique_ptr<Gpu> gpu(Gpu::create_vulkan(argv[1],err));
        if(!gpu) throw std::runtime_error(err);
        std::cout<<"Vulkan: "<<gpu->device_name()<<'\n';
        write_fixture(gpu.get(),"synthetic.fixture",make_tables(false),70001,5);
        auto gate=make_tables(true);gate.p[42]=11;gate.p[54]=1.6f;gate.p[56]=2.4f;
        write_fixture(gpu.get(),"band_double_gate.fixture",gate,64*32,17);
        auto zero=make_tables(false);zero.p[0]=zero.p[1]=zero.p[2]=0.f;
        write_fixture(gpu.get(),"zero_exposure.fixture",zero,128,23,true);
        write_fixture(gpu.get(),"portra400nc.fixture",read_measured(argv[2]),10001,37);
        write_fixture(gpu.get(),"eterna250d.fixture",read_measured(argv[3]),10001,59);
    } catch(const std::exception& e) { std::cerr<<e.what()<<'\n'; return 1; }
}
