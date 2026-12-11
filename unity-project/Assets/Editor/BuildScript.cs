// BuildScript.cs — 放进 Assets/Editor/，菜单 Uma/Build APK 或命令行调用
//
// 它做三件事：
//   1. 没有场景就自动建一个（Bootstrap 靠 RuntimeInitializeOnLoadMethod 自举，场景可以是空的）
//   2. 写进 EditorBuildSettings
//   3. 设好 Player Settings 并出包
using System;
using System.IO;
using UnityEditor;
using UnityEditor.SceneManagement;
using UnityEngine;
using UnityEngine.SceneManagement;

namespace UmaMeta.EditorTools
{
    public static class BuildScript
    {
        const string ScenePath = "Assets/Scenes/Main.unity";
        const string ApkPath = "Build/uma.apk";

        [MenuItem("Uma/1. Prepare Project")]
        public static void PrepareProject()
        {
            EnsureScene();
            ConfigurePlayerSettings();
            AssetDatabase.SaveAssets();
            Debug.Log("[Uma] 工程已准备：场景 + Player Settings");
        }

        [MenuItem("Uma/2. Build APK")]
        public static void BuildAPK()
        {
            EnsureScene();
            ConfigurePlayerSettings();

            Directory.CreateDirectory("Build");
            var opts = new BuildPlayerOptions
            {
                scenes = new[] { ScenePath },
                locationPathName = ApkPath,
                target = BuildTarget.Android,
                options = BuildOptions.None,
            };
            var report = BuildPipeline.BuildPlayer(opts);
            var s = report.summary;
            Debug.Log($"[Uma] 构建结束 result={s.result} size={s.totalSize / 1048576}MB errors={s.totalErrors}");
            if (s.result != UnityEditor.Build.Reporting.BuildResult.Succeeded)
                EditorApplication.Exit(1);
        }

        static void EnsureScene()
        {
            Directory.CreateDirectory("Assets/Scenes");
            if (!File.Exists(ScenePath))
            {
                var scene = EditorSceneManager.NewScene(NewSceneSetup.EmptyScene, NewSceneMode.Single);
                EditorSceneManager.SaveScene(scene, ScenePath);
                Debug.Log("[Uma] 已创建空场景 " + ScenePath);
            }
            EditorBuildSettings.scenes = new[] { new EditorBuildSettingsScene(ScenePath, true) };
        }

        static void ConfigurePlayerSettings()
        {
            PlayerSettings.companyName = "UmaOffline";
            PlayerSettings.productName = "Uma";
            PlayerSettings.SetApplicationIdentifier(BuildTargetGroup.Android, "com.uma.offline");
            PlayerSettings.Android.minSdkVersion = AndroidSdkVersions.AndroidApiLevel26;
            PlayerSettings.Android.targetSdkVersion = AndroidSdkVersions.AndroidApiLevel34;
            PlayerSettings.SetScriptingBackend(BuildTargetGroup.Android, ScriptingImplementation.IL2CPP);
            PlayerSettings.Android.targetArchitectures = AndroidArchitecture.ARM64;
            PlayerSettings.colorSpace = ColorSpace.Linear;
            PlayerSettings.defaultInterfaceOrientation = UIOrientation.Portrait;
            PlayerSettings.SetGraphicsAPIs(BuildTarget.Android, new[] { GraphicsDeviceType.Vulkan, GraphicsDeviceType.OpenGLES3 });
            PlayerSettings.Android.forceInternetPermission = true;
            PlayerSettings.Android.forceSDCardPermission = false;
            PlayerSettings.bundleVersion = "0.1.0";
            PlayerSettings.Android.bundleVersionCode = 1;
        }
    }
}
