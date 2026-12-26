package dev.engine_room.flywheel.backend.compile.core;

import dev.engine_room.flywheel.backend.compile.FlwPrograms;
#if MC < 26.3
import dev.engine_room.flywheel.backend.compile.MojImportPreprocessor;
#endif
#if MC >= 26.3
import dev.engine_room.flywheel.backend.compile.NativeShaderPreprocessor;
import net.minecraft.client.renderer.ShaderDefines;
#endif
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.gl.shader.GlShader;
import dev.engine_room.flywheel.backend.gl.shader.ShaderType;
import dev.engine_room.flywheel.backend.glsl.GlslProfile;
import dev.engine_room.flywheel.backend.glsl.GlslVersion;
import dev.engine_room.flywheel.backend.glsl.SourceComponent;
import dev.engine_room.flywheel.backend.glsl.SourceFile;
import dev.engine_room.flywheel.lib.util.StringUtil;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;

import java.io.File;
import java.io.FileWriter;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Builder style class for compiling shaders.
 * <p>
 * Keeps track of the source files and components used to compile a shader,
 * and interprets/pretty prints any errors that occur.
 */
public class Compilation {
    public static final boolean DUMP_SHADER_SOURCE = System.getProperty("flw.dumpShaderSource") != null;
    private static final Pattern VERSION_LINE = Pattern.compile("(?m)^[ \\t]*#version[^\\r\\n]*");

    private final List<SourceFile> files = new ArrayList<>();
    // Port: retain the generated chunks for diagnostics. Only a failed compile needs a separate file 0.
    private final StringJoiner generatedSource = new StringJoiner("\n", "", "\n").setEmptyValue("");
    private final Set<String> extensions = new LinkedHashSet<>();
    private final StringBuilder defines = new StringBuilder();
    private final Set<String> mojImports = new LinkedHashSet<>();
    private final List<String> components = new ArrayList<>();
    private String versionLine = "";
    private int generatedLines = 0;

    private static void dumpSource(String source, String fileName) {
        if (!DUMP_SHADER_SOURCE) {
            return;
        }

        File file = new File(new File(Minecraft.getInstance().gameDirectory, "flywheel_sources"), fileName);
        // mkdirs of the parent so we don't create a directory named by the leaf file we want to write
        file.getParentFile()
            .mkdirs();
        try (FileWriter writer = new FileWriter(file)) {
            writer.write(source);
        } catch (Exception e) {
            FlwPrograms.LOGGER.error("Could not dump source.", e);
        }
    }

    public static boolean compiledSuccessfully(int handle) {
        return GL20.glGetShaderi(handle, GL20.GL_COMPILE_STATUS) == GL11.GL_TRUE;
    }

    public ShaderResult compile(ShaderType shaderType, String name) {
        var source = driverSource(shaderType, name);
        int handle = GL20.glCreateShader(shaderType.glEnum);

        GlCompat.safeShaderSource(handle, source);
        GL20.glCompileShader(handle);

        var shaderName = name + "." + shaderType.extension;

        var infoLog = GL20.glGetShaderInfoLog(handle);

        if (compiledSuccessfully(handle)) {
            return ShaderResult.success(new GlShader(handle, shaderType, shaderName), infoLog);
        }

        GL20.glDeleteShader(handle);
        return ShaderResult.failure(
                new FailedCompilation(shaderName, files, generatedSource.toString(), source, infoLog));
    }

    /**
     * The text {@link #compile} hands the driver.
     */
    public String driverSource(ShaderType shaderType, String name) {
        #if MC >= 26.3
        var source =
                NativeShaderPreprocessor.preprocess(assembledSource(), name, shaderType.glEnum, ShaderDefines.EMPTY);
        #else
        var source = assembledSource();
        if (source.contains("#moj_import"))
            source = MojImportPreprocessor.flatten(source);
        #endif
        dumpSource(source, name + "." + shaderType.extension);
        return source;
    }

    public String assembledSource() {
        // Join the original bodies directly into the final string after all directives have been collected.
        var out = new StringJoiner("");
        out.add(versionLine);
        for (String ext : extensions) {
            out.add(ext).add("\n");
        }
        out.add(defines);
        for (String moj : mojImports) {
            out.add(moj).add("\n");
        }
        for (String chunk : components) out.add(chunk);
        return out.toString();
    }

    public void version(GlslVersion version) {
        version(version, GlslProfile.CORE);
    }

    public void version(GlslVersion version, GlslProfile profile) {
        versionLine = "#version " + version.version + (profile.token.isEmpty() ? "" : " " + profile.token) + "\n";
    }

    public void enableExtension(String ext) {
        extensions.add("#extension " + ext + " : enable");
    }

    public void requireExtension(String ext) {
        extensions.add("#extension " + ext + " : require");
    }

    public void define(String key, String value) {
        defines.append("#define ")
               .append(key)
               .append(' ')
               .append(value)
               .append('\n');
    }

    public void define(String key) {
        defines.append("#define ")
               .append(key)
               .append('\n');
    }

    public void mojImport(String module) {
        #if MC >= 26.3
        mojImports.add("#include <" + module + ">");
        #else
        mojImports.add("#moj_import <" + module + ">");
        #endif
    }

    public void polyfillFmaIfMissing() {
        polyfillFmaIfMissing(List.of());
    }

    public void polyfillFmaIfMissing(Collection<String> enabledExtensions) {
        if (GlCompat.MAX_GLSL_VERSION.compareTo(GlslVersion.V400) < 0
                && !enabledExtensions.contains("GL_ARB_gpu_shader5")) {
            define("fma(a, b, c) ((a) * (b) + (c))");
        }
    }

    /**
     * Imports a complete host stage before any generated declarations. Its version is supplied by this compilation;
     * host conditional extensions retain their original ordering and defines. Includes must already be resolved by
     * the host. This does not rewrite the host's shader body.
     */
    public void appendNativeStage(SourceComponent component) {
        appendBody(component, VERSION_LINE.matcher(component.source()).replaceAll(""));
    }

    /**
     * Imports a host stage among this compilation's components. Its version is supplied by this compilation and its
     * extensions join the declared ones, as {@link #appendComponent} hoists them; its own defines stay positional.
     */
    public void appendHostStage(SourceComponent component) {
        append(component, VERSION_LINE.matcher(component.source()).replaceAll(""));
    }

    public void appendComponent(SourceComponent component) {
        var source = component.source();
        #if MC >= 26.3
        // 26.3: keep conditional vanilla imports in place for the native stage preprocessor.
        source = source.replace("#moj_import", "#include");
        #endif
        append(component, source);
    }

    private void append(SourceComponent component, String source) {
        if (source.contains("#extension")) {
            source = hoistExtensions(component, source);
        }
        appendBody(component, source);
    }

    private String hoistExtensions(SourceComponent component, String source) {
        var body = new StringBuilder(source.length() + 1);
        int conditionalDepth = 0;
        int start = 0;
        // Preserve the trailing empty line when the source ends in a newline.
        while (start <= source.length()) {
            int end = source.indexOf('\n', start);
            if (end < 0) end = source.length();
            int first = start;
            while (first < end && Character.isWhitespace(source.charAt(first))) first++;
            if (source.startsWith("#extension", first)) {
                String directive = source.substring(first, end).stripTrailing();
                if (conditionalDepth > 0) {
                    throw new IllegalStateException("Conditional #extension in shader body " + component.name()
                            + " ('" + directive + "'): declare per-variant extensions in Java via "
                            + "Compilation.requireExtension, not inside a #ifdef.");
                }
                int comment = directive.indexOf("//");
                extensions.add(comment < 0 ? directive : directive.substring(0, comment).stripTrailing());
            } else {
                body.append(source, start, end).append('\n');
                if (source.startsWith("#if", first)) {
                    conditionalDepth++;
                } else if (source.startsWith("#endif", first) && conditionalDepth > 0) {
                    conditionalDepth--;
                }
            }
            start = end + 1;
        }
        return body.toString();
    }

    private void appendBody(SourceComponent component, String source) {
        if (component instanceof SourceFile file) {
            files.add(file);
            components.add("\n// " + file.name() + "\n#line 0 " + files.size() + '\n');
        } else {
            // Add extra newline to keep line numbers consistent
            generatedSource.add(source);
            components.add("\n// (generated) " + component.name() + "\n#line " + generatedLines + " 0\n");
            generatedLines += StringUtil.countLines(source);
        }
        components.add(source);
    }
}
