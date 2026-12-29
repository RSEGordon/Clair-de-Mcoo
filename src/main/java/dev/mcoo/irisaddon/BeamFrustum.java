package dev.mcoo.irisaddon;

import org.joml.Matrix4fc;
import org.joml.Vector4f;

/** Conservative test of the full cone, including its far disk. */
final class BeamFrustum {
    private final Vector4f[] planes = new Vector4f[4];

    BeamFrustum() {
        for (int i = 0; i < planes.length; i++) planes[i] = new Vector4f();
    }

    void set(Matrix4fc viewProjection) {
        // OpenGL side planes. Ignore depth convention and infinite far planes.
        for (int i = 0; i < planes.length; i++) viewProjection.frustumPlane(i, planes[i]);
    }

    boolean intersects(double x, double y, double z, double dx, double dy, double dz,
                       double length, double radius) {
        for (Vector4f p : planes) {
            double axial = p.x * dx + p.y * dy + p.z * dz;
            double radial = Math.sqrt(Math.max(0, (double)p.x*p.x + (double)p.y*p.y + (double)p.z*p.z - axial*axial));
            double support = p.x*x + p.y*y + p.z*z + p.w + Math.max(0, length*axial + radius*radial);
            // Pad rounding in the camera-relative float transform and the radial bound.
            if (support < -(0.01 + (Math.abs(x)+Math.abs(y)+Math.abs(z)+length+radius)*1e-5)) return false;
        }
        return true;
    }
}
