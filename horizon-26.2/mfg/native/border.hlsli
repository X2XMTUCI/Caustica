// Coordinates are in [-1,1]. Preserve the exact late turn except where
// projection would expose an edge. For a constant shift the slope of the
// mapping stays in [1/3,1], with no fold or repeated last column.
float2 boundedTurn(float2 at, float2 drawn) {
    float2 delta = drawn - at;
    float2 room = 1.0 - sign(delta) * at;
    float2 t = saturate(room / max(3.0 * abs(delta), 1.e-7));
    return at + delta * (t * (2.0 - t));
}
