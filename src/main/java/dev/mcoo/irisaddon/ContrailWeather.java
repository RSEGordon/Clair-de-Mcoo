package dev.mcoo.irisaddon;

/** Game-scale approximation. Minecraft has no free-air temperature or ice-relative humidity field. */
record ContrailWeather(float wing, float exhaust, float lifetime) {
    private static float smooth(double x) {
        float t=(float)Math.clamp(x,0,1);
        return t*t*(3-2*t);
    }

    // Atmospheric moisture entrained by the jet. Keep the luminous trail visible through it.
    ContrailWeather shipWake(double speed) {
        return new ContrailWeather(wing, exhaust * .58f * smooth((speed - 18) / 15), lifetime * .45f);
    }

    static ContrailWeather estimate(double x,double y,double z,float cloudY,float temperature,
                                    boolean precipitation,float rain,float power,float maneuver,
                                    double speed,boolean airborne) {
        if (!airborne || speed < 4) return new ContrailWeather(0,0,0);
        // Spatially continuous moisture bands, stable between frames and shared by nearby aircraft.
        double layer=.14*Math.sin(x*.0021+z*.0013)+.10*Math.sin(z*.003-y*.026);
        float cold=smooth((y-cloudY+26-(temperature-.7)*15)/45);
        // Ground biome dryness shouldn't dry out upper-troposphere ice-supersaturated layers above the clouds.
        double baseMoisture = precipitation ? .70 : (.36 + .32 * cold);
        double moisture=baseMoisture+rain*.22+layer;
        float humidity=smooth((moisture-.36)/.46);
        float ice=smooth((moisture-.60)/.27);
        float thrust=smooth((power-.015)/.62);
        float exhaust=cold*humidity*thrust*smooth((speed-8)/18);
        float wing=smooth((moisture+.39*maneuver-.55)/.37)*(.20f+.8f*maneuver)
                * (1-.80f*cold)*smooth((speed-4)/18);
        return new ContrailWeather(wing,exhaust,2.8f+13*ice);
    }
}
