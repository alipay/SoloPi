"""
Sandboxed Python code execution environment for QwenPaw Android.
Runs user-provided code in a restricted namespace with:
- Blocked dangerous imports (subprocess, socket, etc.)
- Sandboxed file access (restricted to work_dir + skill_dirs)
- Output size limits
- Timeout enforcement via signal
- exec_file support for running Python script files
"""
import sys
import io
import os
import traceback
import json
import signal
import builtins

# IMPORTANT: Store references to original builtins BEFORE any sandboxing
_original_import = builtins.__import__
_original_open = builtins.open

# Blocked modules that are dangerous in a sandbox
BLOCKED_MODULES = frozenset({
    "subprocess",
    "socket", "http.server", "xmlrpc",
    "multiprocessing", "ctypes", "winreg",
    "antigravity", "compileall",
    "pickle", "shelve", "marshal",
})

# Work directory for sandboxed file operations (set by Kotlin side)
_work_dir = None

# Additional directories allowed for read access (skill scripts directories)
# Set by Kotlin side when loading skill scripts
_skill_dirs = []


def set_work_dir(path):
    """Set the working directory for sandboxed file operations."""
    global _work_dir
    _work_dir = path


def set_skill_dirs(dirs):
    """Set additional directories that skill scripts can read from.
    
    Args:
        dirs: list of directory paths (as strings)
    """
    global _skill_dirs
    _skill_dirs = [os.path.abspath(d) for d in (dirs or [])]


def _is_path_allowed(abs_path):
    """Check if a path is within the allowed directories.
    
    Write access: only _work_dir
    Read access: _work_dir + _skill_dirs
    """
    if _work_dir is None:
        return False
    
    work_dir_abs = os.path.abspath(_work_dir)
    
    # Always allow access within work_dir (read + write)
    if abs_path.startswith(work_dir_abs):
        return True
    
    # Allow read access within skill_dirs
    for skill_dir in _skill_dirs:
        if abs_path.startswith(skill_dir):
            return True
    
    return False


def _sandboxed_open(file, mode='r', *args, **kwargs):
    """A sandboxed version of open() that restricts file access to allowed directories."""
    if _work_dir is None:
        raise PermissionError("File access is not available in sandbox mode")
    
    # Resolve the absolute path
    if os.path.isabs(file):
        abs_path = os.path.abspath(file)
    else:
        abs_path = os.path.abspath(os.path.join(_work_dir, file))
    
    # Check the path is within allowed directories
    if not _is_path_allowed(abs_path):
        raise PermissionError(
            f"Access denied: path '{file}' is outside the sandbox directory"
        )
    
    # For write modes, only allow within _work_dir (not skill_dirs)
    write_mode_chars = {'w', 'a', 'x'}
    if mode and (mode[0] in write_mode_chars or '+' in str(mode)):
        work_dir_abs = os.path.abspath(_work_dir)
        if not abs_path.startswith(work_dir_abs):
            raise PermissionError(
                f"Write access denied: path '{file}' is outside the work directory. "
                f"Skill script directories are read-only."
            )
    
    # Use the ORIGINAL open, not the sandboxed one (avoid infinite recursion)
    return _original_open(abs_path, mode, *args, **kwargs)


class _RestrictedImporter:
    """Custom import hook that blocks dangerous modules."""
    
    def find_module(self, fullname, path=None):
        # Block top-level dangerous modules
        top_level = fullname.split('.')[0]
        if top_level in BLOCKED_MODULES:
            return self
        return None
    
    def load_module(self, fullname):
        raise ImportError(
            f"Import of '{fullname}' is blocked in the sandbox for security reasons"
        )


def _restricted_import(name, globals=None, locals=None, fromlist=(), level=0):
    """Restricted __import__ that checks against blocked modules."""
    top_level = name.split('.')[0] if name else ''
    if top_level in BLOCKED_MODULES:
        raise ImportError(
            f"Import of '{name}' is blocked in the sandbox for security reasons"
        )
    return _original_import(name, globals, locals, fromlist, level)


class _TimeoutError(Exception):
    """Custom timeout exception for code execution."""
    pass


def _timeout_handler(signum, frame):
    raise _TimeoutError("Code execution timed out")


def _build_sandbox_globals():
    """Build a restricted globals dict for sandbox execution."""
    safe_builtins = dict(builtins.__dict__)
    safe_builtins['__import__'] = _restricted_import
    safe_builtins['open'] = _sandboxed_open
    # Remove dangerous builtins
    for name in ('execfile', 'reload', 'exit', 'quit', 'breakpoint'):
        safe_builtins.pop(name, None)
    
    return {
        '__builtins__': safe_builtins,
    }


def _install_import_hook():
    """Install the meta_path import hook."""
    sys.meta_path = [
        hook for hook in sys.meta_path
        if not isinstance(hook, _RestrictedImporter)
    ]
    sys.meta_path.insert(0, _RestrictedImporter())


def _uninstall_import_hook():
    """Remove the meta_path import hook."""
    sys.meta_path = [
        hook for hook in sys.meta_path
        if not isinstance(hook, _RestrictedImporter)
    ]


def exec_code(code, timeout=30):
    """
    Execute Python code in a sandboxed environment.
    
    Args:
        code: Python source code to execute
        timeout: Maximum execution time in seconds (default 30)
    
    Returns:
        JSON string with keys: status, stdout, stderr, exit_code
    """
    stdout_buf = io.StringIO()
    stderr_buf = io.StringIO()
    
    sandbox_globals = _build_sandbox_globals()
    
    old_stdout = sys.stdout
    old_stderr = sys.stderr
    
    status = "success"
    exit_code = 0
    
    try:
        _install_import_hook()
        sys.stdout = stdout_buf
        sys.stderr = stderr_buf
        
        # Set timeout alarm (UNIX only, works on Android)
        if timeout > 0:
            signal.signal(signal.SIGALRM, _timeout_handler)
            signal.alarm(timeout)
        
        try:
            # Execute the code with restricted globals
            exec(code, sandbox_globals)
        except _TimeoutError:
            status = "timeout"
            exit_code = 124
        except Exception:
            status = "error"
            exit_code = 1
            stderr_buf.write(traceback.format_exc())
        finally:
            if timeout > 0:
                signal.alarm(0)  # Cancel the alarm
        
    finally:
        sys.stdout = old_stdout
        sys.stderr = old_stderr
        _uninstall_import_hook()
    
    # Get output and truncate if needed
    max_output = 10 * 1024  # 10KB
    stdout_str = stdout_buf.getvalue()
    stderr_str = stderr_buf.getvalue()
    
    if len(stdout_str.encode('utf-8')) > max_output:
        stdout_str = stdout_str[:max_output] + "\n... [truncated]"
    if len(stderr_str.encode('utf-8')) > max_output:
        stderr_str = stderr_str[:max_output] + "\n... [truncated]"
    
    return json.dumps({
        "status": status,
        "exit_code": exit_code,
        "stdout": stdout_str,
        "stderr": stderr_str,
    })


def exec_file(file_path, args=None, timeout=60):
    """
    Execute a Python script file in the sandboxed environment.
    
    Unlike exec_code which runs inline code, exec_file reads a .py file
    and executes it with sys.argv set appropriately, mimicking the 
    behavior of running `python script.py arg1 arg2`.
    
    Args:
        file_path: Absolute path to the Python script file
        args: List of command-line arguments (without script name)
        timeout: Maximum execution time in seconds (default 60)
    
    Returns:
        JSON string with keys: status, stdout, stderr, exit_code
    """
    # Validate the file path is within allowed directories
    abs_path = os.path.abspath(file_path)
    if not _is_path_allowed(abs_path):
        return json.dumps({
            "status": "error",
            "exit_code": 1,
            "stdout": "",
            "stderr": f"Access denied: script path '{file_path}' is outside allowed directories"
        })
    
    # Check file exists
    if not os.path.isfile(abs_path):
        return json.dumps({
            "status": "error",
            "exit_code": 1,
            "stdout": "",
            "stderr": f"Script file not found: {file_path}"
        })
    
    # Read the script source
    try:
        code = _original_open(abs_path, 'r', encoding='utf-8').read()
    except Exception as e:
        return json.dumps({
            "status": "error",
            "exit_code": 1,
            "stdout": "",
            "stderr": f"Failed to read script file: {e}"
        })
    
    stdout_buf = io.StringIO()
    stderr_buf = io.StringIO()
    
    sandbox_globals = _build_sandbox_globals()
    # Add __file__ and __name__ for script execution
    sandbox_globals['__file__'] = abs_path
    sandbox_globals['__name__'] = '__main__'
    
    # Save and set sys.argv
    old_argv = sys.argv
    script_argv = [abs_path]
    if args:
        script_argv.extend([str(a) for a in args])
    sys.argv = script_argv
    
    # Change CWD to the script's directory for relative imports/resolves
    old_cwd = os.getcwd()
    script_dir = os.path.dirname(abs_path)
    
    # Add script directory to sys.path so relative imports work
    script_dir_in_path = script_dir not in sys.path
    if script_dir_in_path:
        sys.path.insert(0, script_dir)
    
    old_stdout = sys.stdout
    old_stderr = sys.stderr
    
    status = "success"
    exit_code = 0
    
    try:
        _install_import_hook()
        sys.stdout = stdout_buf
        sys.stderr = stderr_buf
        
        os.chdir(script_dir)
        
        # Set timeout alarm
        if timeout > 0:
            signal.signal(signal.SIGALRM, _timeout_handler)
            signal.alarm(timeout)
        
        try:
            # Compile first for better error messages
            compiled = compile(code, abs_path, 'exec')
            exec(compiled, sandbox_globals)
        except _TimeoutError:
            status = "timeout"
            exit_code = 124
        except SystemExit as e:
            # sys.exit() in scripts
            if e.code != 0 and e.code is not None:
                status = "error"
                exit_code = e.code if isinstance(e.code, int) else 1
        except Exception:
            status = "error"
            exit_code = 1
            stderr_buf.write(traceback.format_exc())
        finally:
            if timeout > 0:
                signal.alarm(0)  # Cancel the alarm
        
    finally:
        sys.stdout = old_stdout
        sys.stderr = old_stderr
        sys.argv = old_argv
        os.chdir(old_cwd)
        if script_dir_in_path and script_dir in sys.path:
            sys.path.remove(script_dir)
        _uninstall_import_hook()
    
    # Get output and truncate if needed
    max_output = 10 * 1024  # 10KB
    stdout_str = stdout_buf.getvalue()
    stderr_str = stderr_buf.getvalue()
    
    if len(stdout_str.encode('utf-8')) > max_output:
        stdout_str = stdout_str[:max_output] + "\n... [truncated]"
    if len(stderr_str.encode('utf-8')) > max_output:
        stderr_str = stderr_str[:max_output] + "\n... [truncated]"
    
    return json.dumps({
        "status": status,
        "exit_code": exit_code,
        "stdout": stdout_str,
        "stderr": stderr_str,
    })


def list_packages():
    """List installed Python packages using pkg_resources."""
    try:
        import pkg_resources
        packages = sorted(
            f"{d.project_name}=={d.version}" for d in pkg_resources.working_set
        )
        return "\n".join(packages)
    except ImportError:
        # Fallback: try importlib.metadata (Python 3.8+)
        try:
            import importlib.metadata
            packages = sorted(
                f"{d.metadata['Name']}=={d.metadata['Version']}"
                for d in importlib.metadata.distributions()
            )
            return "\n".join(packages)
        except Exception as e:
            return f"Unable to list packages: {e}"
    except Exception as e:
        return f"Error listing packages: {e}"
