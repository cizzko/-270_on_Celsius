package core.math;

public interface Interpolation {
    //не подглядываем сюда
    Interpolation identity = a -> a;
    Interpolation smoothstep = a -> a * a * (3 - 2 * a);
    Interpolation easeInCubic = a -> a * a * a;
    Interpolation easeOutCubic = a -> 1 - (1 - a) * (1 - a) * (1 - a);
    Interpolation backOut = a -> {
        float c1 = 1.70158f;
        float c3 = c1 + 1;
        float t = a - 1;
        return 1 + c3 * t * t * t + c1 * t * t;
    };
    Interpolation expoOut = a -> a >= 1 ? 1 : 1 - (float) Math.pow(2, -10 * a);

    float apply(float a);
}
