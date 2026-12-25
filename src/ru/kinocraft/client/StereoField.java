package ru.kinocraft.client;

/** The right vector at Minecraft yaw zero is -X. Pan in thousandths. */
final class StereoField {
    private StereoField(){}
    static int pan(float yaw,double x,double z){
        double a=Math.toRadians(yaw);
        return (int)Math.round(-950*Math.clamp(Math.cos(a)*x+Math.sin(a)*z,-1,1));
    }
    static double left(int pan){
        return pan<=0?1.0:Math.sqrt((1000.0-pan)/(1000.0+pan));
    }
}
