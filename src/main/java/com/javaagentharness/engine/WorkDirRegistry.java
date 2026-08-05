package com.javaagentharness.engine;

import com.javaagentharness.tools.Registry;

/**
 * 按 Session 工作区解析工具注册表；WorkDir 跟随 Session，不挂在 Engine 上。
 */
@FunctionalInterface
public interface WorkDirRegistry {

    Registry registryFor(String workDir);
}
