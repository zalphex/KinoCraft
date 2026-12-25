#pragma once
#include <opus.h>
// One 40 ms packet. All untrusted codec input stays in a disposable process.
static void audio(bool encoding){
    constexpr int samples=960,rate=24000;
    using Encoder=std::unique_ptr<OpusEncoder,decltype(&opus_encoder_destroy)>;
    using Decoder=std::unique_ptr<OpusDecoder,decltype(&opus_decoder_destroy)>;
    int err;
    Encoder enc(encoding?opus_encoder_create(rate,1,OPUS_APPLICATION_AUDIO,&err):nullptr,opus_encoder_destroy);
    Decoder dec(encoding?nullptr:opus_decoder_create(rate,1,&err),opus_decoder_destroy);
    if(err!=OPUS_OK)throw E_FAIL;
    if(encoding){
        if(opus_encoder_ctl(enc.get(),OPUS_SET_BITRATE(80000))!=OPUS_OK||
           opus_encoder_ctl(enc.get(),OPUS_SET_VBR(1))!=OPUS_OK||
           opus_encoder_ctl(enc.get(),OPUS_SET_COMPLEXITY(6))!=OPUS_OK)throw E_FAIL;
    }
    signal('O');
    opus_int16 pcm[samples];
    uint8_t bytes[1275];
    for(;;){
        if(encoding){
            if(!receive(pcm,sizeof(pcm)))return;
            int n=opus_encode(enc.get(),pcm,samples,bytes,sizeof(bytes));
            if(n<=0)throw E_FAIL;
            auto size=_byteswap_ushort((USHORT)n);
            send(&size,2);send(bytes,n);
        }else{
            USHORT size;
            if(!receive(&size,2))return;
            int n=_byteswap_ushort(size);
            if(!n||n>sizeof(bytes)||!receive(bytes,n))throw E_INVALIDARG;
            if(opus_packet_get_nb_samples(bytes,n,rate)!=samples||
               opus_decode(dec.get(),bytes,n,pcm,samples,0)!=samples){signal(0);continue;}
            signal(1);send(pcm,sizeof(pcm));
        }
    }
}