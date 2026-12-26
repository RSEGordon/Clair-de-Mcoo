// All beam shapes spend the same distance budget through each interface.
float beamFalloff(float travelFraction) {
    return pow(max(0.0, 1.0 - travelFraction), 1.55);
}

float waterScattering(vec3 p, float distanceInWater) {
    return uWaterScatterBoost * exp(-0.032 * distanceInWater) * waterCausticCurtain(p + uCamWorld);
}
