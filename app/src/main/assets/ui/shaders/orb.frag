precision mediump float;

varying vec2 v_uv;
uniform float u_time;
uniform float u_energy;
uniform vec2 u_resolution;

void main() {
    vec2 uv = (v_uv - 0.5) * 2.0;
    float d = length(uv);

    float angle = atan(uv.y, uv.x);
    float wave = sin(angle * 4.0 + u_time * 2.2) * 0.045 * u_energy
               + cos(angle * 7.0 - u_time * 1.6) * 0.025 * u_energy;

    float radius = 0.54 + wave;
    float core = smoothstep(radius + 0.06, radius - 0.14, d);
    float ring = smoothstep(0.08, 0.0, abs(d - radius));
    float halo = exp(-d * 2.7) * 0.65;

    vec3 cyan = vec3(0.22, 0.74, 0.97);
    vec3 indigo = vec3(0.39, 0.40, 0.95);
    vec3 deep = vec3(0.05, 0.12, 0.28);

    float mixFactor = 0.5 + 0.5 * sin(u_time * 1.1 + uv.x * 2.5 - uv.y * 2.0);
    vec3 col = mix(cyan, indigo, mixFactor);

    vec3 finalColor = deep * halo + col * (core * 0.85 + ring * 1.15);
    float alpha = clamp(core + halo * 0.9 + ring * 0.8, 0.0, 1.0);

    gl_FragColor = vec4(finalColor, alpha);
}
