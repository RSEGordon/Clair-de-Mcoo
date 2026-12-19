package dev.mcoo.irisaddon;

/** One contact patch. Measure motion even while the wheel is leaving no marks. */
final class WheelSlip {
    private double x, z, heading;
    private boolean valid;
    private float lateral, lockTime;

    void reset() {
        valid = false;
        lateral = lockTime = 0;
    }

    float sample(double wx, double wz, double yaw, boolean rear, float steerDeg,
                 float speed, float rolling, boolean braking, boolean handbrake, float charge, float dt) {
        // FlyMe's positive steering angle turns towards local +X (negative Minecraft yaw).
        double angle = rear ? yaw : yaw - Math.toRadians(steerDeg);
        double dx = wx - x, dz = wz - z;
        double distance = Math.sqrt(dx * dx + dz * dz);
        if (!valid || distance > 3.2) {
            reset();
            valid = true;
            x = wx;
            z = wz;
            heading = angle;
            return 0;
        }
        // Accumulate short render steps. The midpoint tangent also works across yaw wrap and in reverse.
        if (distance >= .055) {
            double mid = (angle + heading) * .5;
            double side = Math.abs(dx * Math.cos(mid) + dz * Math.sin(mid)) / distance;
            lateral = Double.isFinite(side) ? (float) Math.clamp((side - .17) / .38, 0, 1) : 0;
            x = wx;
            z = wz;
            heading = angle;
        }
        float slip = lateral * Math.clamp((speed - 1f) / 2f, 0f, 1f);
        // A single shared spin channel can only suggest lockup. Require a sustained deficit.
        boolean lock = (handbrake ? rear : braking) && speed > 3 && rolling >= 0 && rolling < speed * .55f;
        lockTime = lock ? lockTime + dt : 0;
        if (lockTime >= .12f) slip = Math.max(slip, 1 - rolling / speed);
        if (rear && charge > .12f && rolling > speed + .1f && Float.isFinite(rolling)) {
            slip = Math.max(slip, Math.min(1f, .5f + charge * .5f));
        }
        return slip;
    }
}
