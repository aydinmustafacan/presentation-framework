"""The same endpoints as ../spring-boot, but Flask does the routing and request handling in Python."""
from flask import Flask, Response, request
import orders

app = Flask(__name__)

@app.get("/ping")
def ping():
    return "pong"

@app.post("/quote")
def quote():
    return Response(orders.quote(request.get_data(as_text=True)), mimetype="application/json")

@app.post("/report")
def report():
    return Response(orders.report(request.get_data(as_text=True)), mimetype="application/json")
