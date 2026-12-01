export class OrbController {
  constructor(canvas, fallbackEl) {
    this.canvas = canvas;
    this.fallbackEl = fallbackEl;
    this.gl = null;
    this.program = null;
    this.rafId = null;
    this.energy = 1.0;
    this.reducedMotion = false;
    this.startTime = performance.now();
  }

  async init(reducedMotion = false) {
    this.reducedMotion = reducedMotion;
    if (reducedMotion || !this.canvas) {
      this.enableFallback();
      return;
    }

    const gl = this.canvas.getContext("webgl", { alpha: true, antialias: true });
    if (!gl) {
      this.enableFallback();
      return;
    }

    try {
      const [vertSrc, fragSrc] = await Promise.all([
        fetch("shaders/orb.vert").then((r) => r.text()),
        fetch("shaders/orb.frag").then((r) => r.text())
      ]);

      const vert = this.compile(gl, gl.VERTEX_SHADER, vertSrc);
      const frag = this.compile(gl, gl.FRAGMENT_SHADER, fragSrc);
      const prog = gl.createProgram();
      gl.attachShader(prog, vert);
      gl.attachShader(prog, frag);
      gl.linkProgram(prog);
      if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) {
        throw new Error("Shader link failed");
      }

      const buf = gl.createBuffer();
      gl.bindBuffer(gl.ARRAY_BUFFER, buf);
      gl.bufferData(
        gl.ARRAY_BUFFER,
        new Float32Array([-1, -1, 1, -1, -1, 1, 1, 1]),
        gl.STATIC_DRAW
      );

      const posLoc = gl.getAttribLocation(prog, "a_position");
      gl.enableVertexAttribArray(posLoc);
      gl.vertexAttribPointer(posLoc, 2, gl.FLOAT, false, 0, 0);

      this.gl = gl;
      this.program = prog;
      this.uTime = gl.getUniformLocation(prog, "u_time");
      this.uEnergy = gl.getUniformLocation(prog, "u_energy");
      this.uRes = gl.getUniformLocation(prog, "u_resolution");

      this.canvas.classList.remove("hidden");
      if (this.fallbackEl) this.fallbackEl.classList.add("hidden");
      this.start();
    } catch (_) {
      this.enableFallback();
    }
  }

  compile(gl, type, src) {
    const shader = gl.createShader(type);
    gl.shaderSource(shader, src);
    gl.compileShader(shader);
    if (!gl.getShaderParameter(shader, gl.COMPILE_STATUS)) {
      throw new Error(gl.getShaderInfoLog(shader));
    }
    return shader;
  }

  enableFallback() {
    if (this.canvas) this.canvas.classList.add("hidden");
    if (this.fallbackEl) {
      this.fallbackEl.classList.remove("hidden");
      if (this.reducedMotion) this.fallbackEl.classList.add("reduced");
    }
  }

  setMode(mode) {
    this.energy = mode === "listening" ? 2.1 : mode === "busy" ? 1.6 : 1.0;
    if (this.fallbackEl) {
      this.fallbackEl.dataset.mode = mode;
    }
  }

  start() {
    if (!this.gl || this.rafId) return;
    const render = () => {
      const gl = this.gl;
      if (!gl) return;
      gl.viewport(0, 0, this.canvas.width, this.canvas.height);
      gl.clearColor(0, 0, 0, 0);
      gl.clear(gl.COLOR_BUFFER_BIT);
      gl.useProgram(this.program);
      gl.uniform1f(this.uTime, (performance.now() - this.startTime) / 1000);
      gl.uniform1f(this.uEnergy, this.energy);
      gl.uniform2f(this.uRes, this.canvas.width, this.canvas.height);
      gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
      this.rafId = requestAnimationFrame(render);
    };
    this.rafId = requestAnimationFrame(render);
  }

  stop() {
    if (this.rafId) {
      cancelAnimationFrame(this.rafId);
      this.rafId = null;
    }
  }
}
