package com.wangshaojie.libretv;

/** Allowed global VOD speeds. Live streams never inherit the VOD setting. */
final class PlaybackSpeed {
    private static final float[] VALUES={0.75f,1f,1.25f,1.5f,2f};
    private static final String[] LABELS={"0.75×","1.0×","1.25×","1.5×","2.0×"};
    static final float DEFAULT=1f;
    private static final int DEFAULT_INDEX=1;

    private PlaybackSpeed(){}

    static int index(float speed){
        for(int n=0;n<VALUES.length;n++)if(Float.compare(speed,VALUES[n])==0)return n;
        return DEFAULT_INDEX;
    }

    static float fromIndex(int index){
        return index>=0&&index<VALUES.length?VALUES[index]:DEFAULT;
    }

    /** Reject malformed, non-finite and unlisted values instead of rounding them. */
    static float normalize(float speed){return fromIndex(index(speed));}

    static float forItem(float vodSpeed,boolean live){return live?DEFAULT:normalize(vodSpeed);}

    static String label(float speed){return LABELS[index(speed)];}

    static String[] options(){return LABELS.clone();}
}
