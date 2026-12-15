/*
 * Copyright 2013-2016 must-be.org
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package consulo.dotnet.microsoft.debugger;

import consulo.application.ReadAction;
import consulo.dotnet.debugger.DotNetDebugContext;
import consulo.dotnet.debugger.impl.DotNetDebugProcessBase;
import consulo.dotnet.debugger.impl.DotNetSuspendContext;
import consulo.dotnet.debugger.impl.breakpoint.DotNetBreakpointEngine;
import consulo.dotnet.debugger.impl.breakpoint.DotNetBreakpointUtil;
import consulo.dotnet.debugger.proxy.DotNetNotSuspendedException;
import consulo.dotnet.microsoft.debugger.breakpoint.MicrosoftBreakpointUtil;
import consulo.dotnet.microsoft.debugger.proxy.MicrosoftThreadProxy;
import consulo.dotnet.microsoft.debugger.proxy.MicrosoftVirtualMachineProxy;
import consulo.dotnet.util.DebugConnectionInfo;
import consulo.execution.debug.XDebugSession;
import consulo.execution.debug.breakpoint.XBreakpoint;
import consulo.execution.debug.breakpoint.XLineBreakpoint;
import consulo.logging.Logger;
import consulo.util.collection.MultiMap;
import consulo.util.lang.TimeoutUtil;
import jakarta.annotation.Nonnull;
import mssdw.*;
import mssdw.connect.Connector;
import mssdw.event.*;
import mssdw.request.BreakpointRequest;
import mssdw.request.EventRequestManager;

import java.io.IOException;
import java.util.Collection;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * @author VISTALL
 * @since 2016-08-05
 */
public class MicrosoftDebugThread extends Thread {
    private static final Logger LOGGER = Logger.getInstance(MicrosoftDebugThread.class);

    private final XDebugSession mySession;
    private final MicrosoftDebugProcess myDebugProcess;
    private final DebugConnectionInfo myDebugConnectionInfo;
    private final DotNetBreakpointEngine myBreakpointEngine = new DotNetBreakpointEngine();
    private final Queue<Predicate<MicrosoftVirtualMachineProxy>> myQueue = new ConcurrentLinkedQueue<>();

    private MicrosoftVirtualMachineProxy myVirtualMachine;
    private boolean myStop;

    public MicrosoftDebugThread(XDebugSession session, MicrosoftDebugProcess debugProcess, DebugConnectionInfo debugConnectionInfo) {
        super("MicrosoftDebugThread: " + new Random().nextInt());
        mySession = session;
        myDebugProcess = debugProcess;
        myDebugConnectionInfo = debugConnectionInfo;
    }

    public void setStop() {
        if (myVirtualMachine != null) {
            try {
                myVirtualMachine.dispose();
            }
            catch (Exception e) {
                //
            }
        }
        connectionStopped();
    }

    private void connectionStopped() {
        myStop = true;
        myVirtualMachine = null;
    }

    @Override
    public void run() {
        VirtualMachine virtualMachine = null;
        SocketAttachingConnector l = new SocketAttachingConnector();
        Map<String, Connector.Argument> argumentMap = l.defaultArguments();
        argumentMap.get("hostname").setValue(myDebugConnectionInfo.getHost());
        argumentMap.get("port").setValue(String.valueOf(myDebugConnectionInfo.getPort()));
        argumentMap.get("timeout").setValue("10000");

        int tryCount = 5;
        while (tryCount != 0) {
            try {
                virtualMachine = l.attach(argumentMap);
                break;
            }
            catch (Exception e) {
                tryCount--;
                TimeoutUtil.sleep(100);
            }
        }

        if (virtualMachine == null) {
            return;
        }

        myVirtualMachine = new MicrosoftVirtualMachineProxy(virtualMachine);

        virtualMachine.enableEvents(EventKind.MODULE_LOAD);

        final Collection<? extends XLineBreakpoint<?>> breakpoints = myDebugProcess.getLineBreakpoints();
        for (XLineBreakpoint<?> breakpoint : breakpoints) {
            DotNetBreakpointUtil.updateLineBreakpointIcon(mySession.getProject(), null, breakpoint);
        }

        final MultiMap<String, XLineBreakpoint<?>> map = new MultiMap<>();

        ReadAction.run(() -> {
            for (XLineBreakpoint<?> breakpoint : breakpoints) {
                String modulePath = MicrosoftBreakpointUtil.getModulePath(mySession.getProject(), breakpoint);
                if (modulePath != null) {
                    map.putValue(modulePath, breakpoint);
                }
            }
        });

		/*Collection<? extends XBreakpoint<DotNetExceptionBreakpointProperties>> exceptionBreakpoints = myDebugProcess.getExceptionBreakpoints();
        for(XBreakpoint<DotNetExceptionBreakpointProperties> exceptionBreakpoint : exceptionBreakpoints)
		{
			String vmQName = exceptionBreakpoint.getProperties().VM_QNAME;
			if(!StringUtil.isEmpty(vmQName))
			{
				continue;
			}
			MonoBreakpointUtil.createExceptionRequest(myVirtualMachine, exceptionBreakpoint, null);
		}

		Collection<? extends XLineBreakpoint<DotNetMethodBreakpointProperties>> methodBreakpoints = myDebugProcess.getMethodBreakpoints();
		for(XLineBreakpoint<DotNetMethodBreakpointProperties> lineBreakpoint : methodBreakpoints)
		{
			MonoBreakpointUtil.createMethodRequest(mySession, myVirtualMachine, lineBreakpoint);
		} */

        try {
            virtualMachine.eventQueue().remove(); //Wait VMStart
            try {
                virtualMachine.resume();
            }
            catch (Exception e) {
                //
            }
        }
        catch (InterruptedException e) {
            LOGGER.error(e);
            return;
        }

        EventRequestManager eventRequestManager = virtualMachine.eventRequestManager();

        while (!myStop) {
            processCommands(myVirtualMachine);

            EventQueue eventQueue = virtualMachine.eventQueue();
            EventSet eventSet;
            try {
                boolean stopped = false;

                while ((eventSet = eventQueue.remove(1)) != null) {
                    for (final Event event : eventSet) {
                        if (event instanceof ModuleLoadEvent) {
                            String path = ((ModuleLoadEvent) event).getPath();
                            myVirtualMachine.addLoadedModule(path);
                            Collection<XLineBreakpoint<?>> targetBreakpoints = map.get(path);
                            for (XLineBreakpoint<?> targetBreakpoint : targetBreakpoints) {
                                DebugInformationResult debugOffset = myVirtualMachine.getDelegate()
                                    .findDebugOffset(targetBreakpoint.getPresentableFilePath(), targetBreakpoint.getLine() + 1, -1);
                                if (debugOffset != null) {
                                    BreakpointRequest breakpointRequest = eventRequestManager.createBreakpointRequest(debugOffset);
                                    myVirtualMachine.putRequest(targetBreakpoint, breakpointRequest);
                                    breakpointRequest.enable();
                                }

                                DotNetBreakpointUtil.updateLineBreakpointIcon(
                                    mySession.getProject(),
                                    debugOffset != null,
                                    targetBreakpoint
                                );
                            }
                        }
                        else if (event instanceof BreakpointEvent) {
                            XBreakpoint<?> breakpoint = myVirtualMachine.findBreakpointByRequest(event.request());
                            stopped = true;

                            DotNetDebugContext debugContext = myDebugProcess.createDebugContext(myVirtualMachine, breakpoint);
                            if (breakpoint != null) {
                                MicrosoftThreadProxy threadProxy = new MicrosoftThreadProxy(myVirtualMachine, eventSet.eventThread());

                                XLineBreakpoint<?> lineBreakpoint = (XLineBreakpoint<?>) breakpoint;
                                final String logMessage =
                                    myBreakpointEngine.tryEvaluateBreakpointLogMessage(threadProxy, lineBreakpoint, debugContext);

                                if (myBreakpointEngine.tryEvaluateBreakpointCondition(threadProxy, lineBreakpoint, debugContext)) {
                                    DotNetSuspendContext suspendContext =
                                        new DotNetSuspendContext(debugContext, eventSet.eventThread().id());

                                    mySession.breakpointReached(breakpoint, logMessage, suspendContext);
                                }
                                else {
                                    stopped = false;
                                }
                            }
                            else {
                                final Object property = event.request().getProperty(DotNetDebugProcessBase.RUN_TO_CURSOR);
                                if (property != null) {
                                    event.request().delete();
                                }

                                mySession.positionReached(new DotNetSuspendContext(debugContext, eventSet.eventThread().id()), true);
                            }
                        }
                        else if (event instanceof StepEvent) {
                            DotNetDebugContext context = myDebugProcess.createDebugContext(myVirtualMachine, null);

                            mySession.positionReached(new DotNetSuspendContext(context, eventSet.eventThread().id()));
                            stopped = true;
                        }
                        /*else if(event instanceof UserBreakEvent)
                        {
							DotNetDebugContext context = myDebugProcess.createDebugContext(myVirtualMachine, null);
							mySession.positionReached(new DotNetSuspendContext(context, MonoThreadProxy.getIdFromThread(myVirtualMachine, eventSet.eventThread())));
							stopped = true;
							focusUI = true;
						}   */
                        else if (event instanceof VMDeathEvent) {
                            connectionStopped();
                            return;
                        }
                        /*else if(event instanceof UserLogEvent)
						{
							//int level = ((UserLogEvent) event).getLevel();
							String category = ((UserLogEvent) event).getCategory();
							String message = ((UserLogEvent) event).getMessage();

							ConsoleView consoleView = mySession.getConsoleView();
							consoleView.print("[" + category + "] " + message + "\n", ConsoleViewContentType.USER_INPUT);
						}
						else if(event instanceof ExceptionEvent)
						{
							XBreakpoint<?> breakpoint = myVirtualMachine.findBreakpointByRequest(event.request());
							DotNetDebugContext context = myDebugProcess.createDebugContext(myVirtualMachine, breakpoint);

							DotNetSuspendContext suspendContext = new DotNetSuspendContext(context, MonoThreadProxy.getIdFromThread(myVirtualMachine, eventSet.eventThread()));
							if(breakpoint != null)
							{
								mySession.breakpointReached(breakpoint, null, suspendContext);
							}
							else
							{
								mySession.positionReached(suspendContext);
								focusUI = true;
							}
							stopped = true;
						}
						else if(event instanceof MethodEntryEvent)
						{
							//
						}
						else if(event instanceof MethodExitEvent)
						{
							//
						}  */
                        else {
                            LOGGER.error("Unknown event " + event.getClass().getSimpleName());
                        }
                    }

                    if (stopped) {
                        myVirtualMachine.stopStepRequests();

                        myDebugProcess.setPausedEventSet(eventSet);

                        break;
                    }
                    else {
                        try {
                            virtualMachine.resume();
                            break;
                        }
                        catch (NotSuspendedException ignored) {
                            // when u attached - app is not suspended
                        }
                    }
                }
            }
            catch (VMDisconnectedException | IOException e) {
                connectionStopped();
            }
            catch (DotNetNotSuspendedException e) {
                // dont interest
            }
            catch (Throwable e) {
                LOGGER.error(e);
            }
        }
    }

    private void processCommands(MicrosoftVirtualMachineProxy virtualMachine) {
        Predicate<MicrosoftVirtualMachineProxy> processor;
        while ((processor = myQueue.poll()) != null) {
            if (processor.test(virtualMachine)) {
                virtualMachine.resume();
            }
        }
    }

    public XDebugSession getSession() {
        return mySession;
    }

    public void invoke(@Nonnull Consumer<MicrosoftVirtualMachineProxy> processor) {
        if (myVirtualMachine == null) {
            return;
        }
        myVirtualMachine.invoke(() -> processor.accept(myVirtualMachine));
    }

    public void addCommand(Predicate<MicrosoftVirtualMachineProxy> processor) {
        myQueue.add(processor);
    }

    public boolean isConnected() {
        return myVirtualMachine != null;
    }
}

